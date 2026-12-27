#!/usr/bin/env python3
"""extract_spin_model.py 的单元测试。

覆盖：
  1. `_spin` 骨骼收集：cogwheel 的 7 个元素全部命中；
  2. 坐标换算：生成结果与 Java 参考模型 `cogwheel.json` 逐项一致（+8）；
  3. 多模型：默认 10 个模型的元素数 / 总数与骨骼判定一致；
  4. `_orient_*` 固定旋转：90° 旋转能烘焙进元素几何（轴对齐），非 90° 倍数会明确报错；
  5. 输出 JSON 合法：CLI 写盘后可直接 `json.load`。

运行：
    python -m pytest tools/test_extract_spin_model.py -q
"""
from __future__ import annotations

import json
import subprocess
import sys
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
SCRIPT = TOOLS_DIR / "extract_spin_model.py"
sys.path.insert(0, str(TOOLS_DIR))

import extract_spin_model as esm  # noqa: E402

# 默认 10 个模型的元素数（必须与 bbmodel 的 elements 总数相等，即所有元素都在 _spin 下）。
EXPECTED_ELEMENT_COUNTS = {
    "cogwheel": 7,
    "large_cogwheel": 16,
    "shaft": 1,
    "hand_crank": 5,
    "andesite_encased_cogwheel": 7,
    "brass_encased_cogwheel": 7,
    "andesite_encased_large_cogwheel": 16,
    "brass_encased_large_cogwheel": 16,
    "andesite_encased_shaft": 1,
    "brass_encased_shaft": 1,
}


def test_cogwheel_spin_collects_all_elements_and_verifies_coordinates() -> None:
    doc = json.loads(esm.DEFAULT_INPUT.read_text(encoding="utf-8"))
    model, selected, groups = esm.build_model(doc, esm.DEFAULT_TEXTURE_ROOT)

    assert groups == ["create_cogwheel_spin"]
    assert len(selected) == 7
    assert len(model["elements"]) == 7
    assert model["parent"] == "block/block"

    reference = json.loads(esm.DEFAULT_REFERENCE.read_text(encoding="utf-8"))
    ref_by_name = {e["name"]: e for e in reference["elements"]}
    for element in model["elements"]:
        ref = ref_by_name[element["name"]]
        # 参考模型本身就是 Minecraft 0..16 体系；bbmodel 是它 -8 后的产物，
        # 所以生成结果必须与参考模型逐项相等（等价于对 bbmodel 做 +8）。
        assert element["from"] == [float(v) for v in ref["from"]]
        assert element["to"] == [float(v) for v in ref["to"]]


def test_all_default_models_pass_bone_rules_and_extract_every_element() -> None:
    """10 个默认模型都必须满足：1 根 _spin、所有元素都在它下面、无非 spin 动件。"""
    for model_id, expected in EXPECTED_ELEMENT_COUNTS.items():
        input_path, _, _ = esm.paths_for(model_id)
        doc = json.loads(input_path.read_text(encoding="utf-8"))
        analysis = esm.analyze_model(doc)
        assert len(analysis["spin_names"]) == 1, model_id
        assert analysis["spin_element_counts"][analysis["spin_names"][0]] == expected, model_id
        assert analysis["element_count"] == expected, model_id
        assert analysis["non_spin_moving"] == [], model_id

        model, selected, _ = esm.build_model(doc, esm.DEFAULT_TEXTURE_ROOT)
        assert len(selected) == expected, model_id
        assert len(model["elements"]) == expected, model_id


def test_gearbox_is_rejected_for_multiple_spin_bones() -> None:
    """齿轮箱有 4 根 _spin_<方向>，必须明确拒绝整体旋转。"""
    doc = json.loads((esm.DEFAULT_MODEL_DIR / "create_gearbox.bbmodel").read_text(encoding="utf-8"))
    analysis = esm.analyze_model(doc)
    assert len(analysis["spin_names"]) == 4
    try:
        esm.build_model(doc, esm.DEFAULT_TEXTURE_ROOT)
    except ValueError as error:
        assert "多骨骼模型不支持整体旋转" in str(error)
    else:
        raise AssertionError("gearbox 应被拒绝")


def test_orient_group_rotation_is_baked_into_element_rotation() -> None:
    """`_orient_*` 的固定旋转优先写进元素的 rotation（单轴、无自身旋转的简单场景）。"""
    element = {
        "name": "Axis",
        "from": [-1.0, -1.0, -1.0],
        "to": [1.0, 1.0, 1.0],
        "faces": {},
        "type": "cube",
    }
    group = {"name": "x_orient_east", "rotation": [0.0, 0.0, 90.0], "origin": [0.0, 0.0, 0.0]}
    baked = esm.bake_orient(element, [group], label="Axis")
    # 绕 Z +90°：直接写成元素 rotation，原点沿用 _orient_* 的原点。
    assert baked["rotation"] == [0.0, 0.0, 90.0]
    assert baked["origin"] == [0.0, 0.0, 0.0]
    assert baked["from"] == [-1.0, -1.0, -1.0]
    assert baked["to"] == [1.0, 1.0, 1.0]

    # 非 90° 倍数 + 有自身旋转时不能无损烘焙，必须报错而不是生成错模型。
    rotated = dict(element)
    rotated["rotation"] = [0.0, 45.0, 0.0]
    rotated["origin"] = [0.0, 0.0, 0.0]
    group45 = {"name": "x_orient_east", "rotation": [0.0, 0.0, 45.0], "origin": [0.0, 0.0, 0.0]}
    try:
        esm.bake_orient(rotated, [group45], label="Axis")
    except ValueError as error:
        assert "不是轴对齐长方体" in str(error)
    else:
        raise AssertionError("45° 组合旋转应被拒绝")


def test_cli_output_is_valid_json(tmp_path: Path) -> None:
    output = tmp_path / "cogwheel_spin.json"
    subprocess.run(
        [sys.executable, str(SCRIPT), "--output", str(output), "--model", "cogwheel"],
        check=True,
        cwd=TOOLS_DIR.parent,
        capture_output=True,
        text=True,
    )
    model = json.loads(output.read_text(encoding="utf-8"))
    assert len(model["elements"]) == 7
    assert model["textures"]["2"] == "create:block/cogwheel"


def test_cli_generates_all_default_models(tmp_path: Path) -> None:
    """默认参数处理全部 10 个模型：每个输出都能 json.load 且元素数正确。"""
    for model_id, expected in EXPECTED_ELEMENT_COUNTS.items():
        output = tmp_path / f"{model_id}_spin.json"
        subprocess.run(
            [sys.executable, str(SCRIPT), "--model", model_id, "--output", str(output)],
            check=True,
            cwd=TOOLS_DIR.parent,
            capture_output=True,
            text=True,
        )
        model = json.loads(output.read_text(encoding="utf-8"))
        assert len(model["elements"]) == expected, model_id


# ---------------------------------------------------------------- 轴承双层（旋转层 + 静态层）


def test_bearing_two_layer_split_keeps_every_element_exactly_once() -> None:
    """轴承的 Axis 必须进旋转层、Top 必须进静态层，两层合起来恰好覆盖全部元素且不重复。

    这条测试防的是：若 Top 被漏掉，顶板在游戏里消失；若 Top 进了旋转层，顶板会跟着轴自转。
    """
    for model_id in esm.STATIC_LAYER_MODELS:
        input_path, _, _ = esm.paths_for(model_id)
        doc = json.loads(input_path.read_text(encoding="utf-8"))
        spin_model, spin_selected, _ = esm.build_model(doc, esm.DEFAULT_TEXTURE_ROOT, allow_root_static=True)
        static_model, static_selected = esm.build_static_model(doc, esm.DEFAULT_TEXTURE_ROOT, model_id)
        assert [e["name"] for e in spin_selected] == ["Axis"], model_id
        assert [e["name"] for e in static_selected] == ["Top"], model_id
        spin_uuids = {e["uuid"] for e in spin_selected}
        static_uuids = {e["uuid"] for e in static_selected}
        assert not spin_uuids & static_uuids, model_id
        assert spin_uuids | static_uuids == {e["uuid"] for e in doc["elements"]}, model_id
        # Top 与 Create 原物品模型（bearing/item_<id>.json 的 Top）同坐标：0,12,0 → 16,16,16。
        top = static_model["elements"][0]
        assert top["from"] == [0.0, 12.0, 0.0] and top["to"] == [16.0, 16.0, 16.0], model_id
        axis = spin_model["elements"][0]
        assert axis["from"] == [6.0, 0.0, 6.0] and axis["to"] == [10.0, 8.0, 10.0], model_id


def test_bearing_without_allow_flag_is_still_rejected() -> None:
    """不开双层开关时，轴承仍须被旋转层拒绝（防止其它件静默丢掉静态附件）。"""
    input_path, _, _ = esm.paths_for("mechanical_bearing")
    doc = json.loads(input_path.read_text(encoding="utf-8"))
    try:
        esm.build_model(doc, esm.DEFAULT_TEXTURE_ROOT)
    except ValueError as error:
        assert "Top" in str(error)
    else:
        raise AssertionError("未开 allow_root_static 时轴承应被拒绝")


def test_clockwork_bearing_static_uses_own_side_texture() -> None:
    """发条轴承 bbmodel 错嵌了 mechanical_bearing_side；静态层必须改回 clockwork_bearing_side。"""
    input_path, _, _ = esm.paths_for("clockwork_bearing")
    doc = json.loads(input_path.read_text(encoding="utf-8"))
    static_model, _ = esm.build_static_model(doc, esm.DEFAULT_TEXTURE_ROOT, "clockwork_bearing")
    assert "create:block/clockwork_bearing_side" in static_model["textures"].values()
    assert "create:block/mechanical_bearing_side" not in static_model["textures"].values()


# ---------------------------------------------------------------- 同轴连续堆叠合并模型（_spin_xN）


def test_merge_whitelist_matches_expected() -> None:
    """白名单三件 + 倍数 2/4/8（必须与插件 SpinMergePlanner.MERGE_AXIAL_THICKNESS 一致）。"""
    assert set(esm.MERGE_MODELS) == {"large_water_wheel", "water_wheel", "shaft"}
    assert tuple(esm.MERGE_SCALES) == (2, 4, 8)


def test_partial_merges_static_keys_match_plugin_static_layer_ids() -> None:
    """PARTIAL_MERGES 中 static 侧的键 == 插件 STATIC_LAYER_CE_IDS 去掉轴承三件。

    static 侧每件都会生成 `<id>_static.json` 并需要在 SpinLayerTicker.STATIC_LAYER_CE_IDS
    里才会被真正 spawn；两边漏一个就是"生成的静态层没人渲染"或"spawn 时物品缺失"。
    """
    import re as _re

    ticker = (TOOLS_DIR.parent / "plugin/src/main/kotlin/com/linmumua/mucreate/rotation/display/SpinLayerTicker.kt").read_text(encoding="utf-8")
    m = _re.search(r"STATIC_LAYER_CE_IDS\s*:\s*Set<String>\s*=\s*linkedSetOf\((.*?)\n\s*\)", ticker, _re.S)
    assert m, "找不到 SpinLayerTicker.STATIC_LAYER_CE_IDS"
    static_ids = set(_re.findall(r'"([a-z0-9_]+)"', _re.sub(r"//[^\n]*", "", m.group(1))))

    bearings = {"mechanical_bearing", "clockwork_bearing", "windmill_bearing"}
    machine_static = {mid for mid, spec in esm.PARTIAL_MERGES.items() if spec.get("static")}

    assert machine_static == static_ids - bearings, (
        f"PARTIAL_MERGES 的 static 件应与 STATIC_LAYER_CE_IDS 去掉轴承后一致；"
        f"差异={machine_static ^ (static_ids - bearings)}"
    )


def test_partial_merges_static_models_are_generated_and_valid() -> None:
    """每件配置了 static partial 的机器，其 `<id>_static.json` 必须已生成且几何合法。"""
    for model_id, spec in esm.PARTIAL_MERGES.items():
        if not spec.get("static"):
            continue
        path = esm.DEFAULT_BLOCK_MODEL_DIR / f"{model_id}_static.json"
        assert path.is_file(), f"缺少生成的静态层模型 {path}（先跑 extract_spin_model.py）"
        model = json.loads(path.read_text(encoding="utf-8"))
        assert model["elements"], model_id
        # 元素坐标必须落在可信渲染范围 [-16,32]，否则整模加载失败。
        for element in model["elements"]:
            for a, b in zip(element["from"], element["to"]):
                assert -16 - 1e-6 <= a <= b <= 32 + 1e-6, (model_id, element.get("name"))


def test_build_merged_model_replicates_and_compresses_each_scale() -> None:
    """xN 模型：元素数 = 单件 × N；轴向压缩到 Y∈[0,16]；XZ 与单件逐字相同；几何合法。"""
    for model_id in esm.MERGE_MODELS:
        base_path = esm.DEFAULT_BLOCK_MODEL_DIR / f"{model_id}_spin.json"
        assert base_path.is_file(), f"缺少基础模型 {base_path}（先跑 extract_spin_model.py）"
        base = json.loads(base_path.read_text(encoding="utf-8"))
        base_count = len(base["elements"])
        for n in esm.MERGE_SCALES:
            merged = esm.build_merged_model(base, n)
            # 元素数 = 单件 × N。
            assert len(merged["elements"]) == base_count * n, (model_id, n)
            # 张量、贴图表与基础模型一致。
            assert merged["textures"] == base["textures"], (model_id, n)
            assert merged["parent"] == "block/block"
            # 轴向压缩：所有元素 Y 落在 [0,16]（不超可信范围）。
            ys = []
            for element in merged["elements"]:
                ys.extend([element["from"][1], element["to"][1]])
                # 每个元素 from <= to。
                for a, b in zip(element["from"], element["to"]):
                    assert a <= b + 1e-9
            assert min(ys) >= -1e-6 and max(ys) <= esm.MODEL_PIXELS_PER_BLOCK + 1e-6, (model_id, n)
            # XZ 与单件（第 0 份）逐字相同：取第一份 copy 的第一个元素比对 XZ。
            first_src = base["elements"][0]
            first_merged = merged["elements"][0]
            assert first_merged["from"][0] == first_src["from"][0], (model_id, n)
            assert first_merged["from"][2] == first_src["from"][2], (model_id, n)
            assert first_merged["to"][0] == first_src["to"][0], (model_id, n)
            assert first_merged["to"][2] == first_src["to"][2], (model_id, n)
            # 几何校验（可信坐标范围、Y 交格等）。
            esm.validate_item_display_geometry(merged, f"{model_id}_x{n}")


def test_merged_model_compresses_total_span_to_one_block() -> None:
    """N 份拼贴后总 Y 跨度应为 16 像素（1 格），否则实体放大 N 倍后会超格。"""
    base = json.loads((esm.DEFAULT_BLOCK_MODEL_DIR / "shaft_spin.json").read_text(encoding="utf-8"))
    for n in esm.MERGE_SCALES:
        merged = esm.build_merged_model(base, n)
        ys = [v for e in merged["elements"] for v in (e["from"][1], e["to"][1])]
        assert abs((max(ys) - min(ys)) - esm.MODEL_PIXELS_PER_BLOCK) < 1e-6, (n, min(ys), max(ys))


def test_build_merged_model_rejects_non_y_rotation() -> None:
    """绕 X/Z 的元素在 Y 方向非等比压缩会被破坏，必须明确拒绝而不是静默生成错模型。"""
    base = {
        "parent": "block/block",
        "textures": {},
        "elements": [
            {
                "name": "bad",
                "from": [0, 0, 0],
                "to": [16, 16, 16],
                "faces": {},
                "rotation": {"angle": 45.0, "axis": "x", "origin": [0, 0, 0]},
            }
        ],
    }
    try:
        esm.build_merged_model(base, 2)
    except ValueError as error:
        assert "旋转轴" in str(error)
    else:
        raise AssertionError("绕 X 旋转的元素应被拒绝")


def test_cli_generates_merged_variants(tmp_path: Path) -> None:
    """CLI 处理白名单件时会一并写出 _spin_x2/_x4/_x8。"""
    output = tmp_path / "large_water_wheel_spin.json"
    subprocess.run(
        [sys.executable, str(SCRIPT), "--model", "large_water_wheel", "--output", str(output)],
        check=True,
        cwd=TOOLS_DIR.parent,
        capture_output=True,
        text=True,
    )
    for n in esm.MERGE_SCALES:
        variant = tmp_path / f"large_water_wheel_spin_x{n}.json"
        assert variant.is_file(), f"缺少合并模型 {variant}"
        merged = json.loads(variant.read_text(encoding="utf-8"))
        base = json.loads(output.read_text(encoding="utf-8"))
        assert len(merged["elements"]) == len(base["elements"]) * n

