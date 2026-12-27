#!/usr/bin/env python3
"""把 Java 版方块模型（models/block/*.json）转成 BetterModel 可读的 .bbmodel。

**schema 以 BetterModel 3.6.0 自带可加载模型为准**（blue_wizard.bbmodel 逆向）：
  * elements[]: {name, from, to, origin, faces{north: {uv, texture:<int 索引>}}, type:"cube", uuid}
  * textures[]: {name, source:"data:image/png;base64,…", internal:true, width/height, id, uuid}
  * groups[]  : 骨骼定义 {uuid, name, origin, rotation, children:[cube uuid], …}
  * outliner[]: 根节点 {uuid, children:[group uuid], isOpen}
  * animations[]: {uuid, name, loop:"loop", length, snapping, animators:{boneUuid:{…, keyframes}}}
  * keyframe.data_points 的 x/y/z 是**字符串**

坐标换算：Java 原点在方块角（0..16）→ bbmodel 原点在方块中心 → 三轴统一 -8。

用法：
  python tools/java_model_to_bbmodel.py --model <java.json> --name create_cogwheel --out models/create_cogwheel.bbmodel
  python tools/java_model_to_bbmodel.py --lint models/create_cogwheel.bbmodel
"""
from __future__ import annotations

import argparse
import base64
import io
import json
import sys
import uuid
from pathlib import Path

FACES = ("north", "south", "east", "west", "up", "down")

# 原版贴图来源（服务端 jar 不含 textures/block）。第一个存在的会被用。
VANILLA_DIRS: list[Path] = [Path("E:/模型/output")]


def stable_uuid(seed: str) -> str:
    return str(uuid.uuid5(uuid.NAMESPACE_URL, f"mucreate:{seed}"))


# 打包 jar 的默认位置（用于展开 parent 链）
DEFAULT_JAR = Path("upstream/create-1.21.1-6.0.10.jar")

ROOT = Path(__file__).resolve().parent.parent

# ---------------------------------------------------------------- jar 读取缓存
#
# 批量模式要对 800+ 个模型各走一遍 parent 链，每次 resolve_from_jar 都新开一次
# ZipFile 会把总耗时推到几十秒（实测 ~5000 次开包）。这里把 zip 句柄与模型
# JSON 都缓存住：模型 JSON 只读、只被浅拷贝，不会被改写。
_JAR_ZIPS: dict[str, "object"] = {}
_JAR_NAMES: dict[str, set[str]] = {}
_JAR_MODELS: dict[tuple[str, str], dict | None] = {}


def jar_model(jar: Path, model_ref: str) -> dict | None:
    """按 `create:block/x` 从 jar 取模型 JSON；不存在返回 None（原版模型就属于这种）。"""
    import zipfile

    key = (str(jar), model_ref)
    if key in _JAR_MODELS:
        return _JAR_MODELS[key]
    jkey = str(jar)
    if jkey not in _JAR_ZIPS:
        z = zipfile.ZipFile(jar)
        _JAR_ZIPS[jkey] = z
        _JAR_NAMES[jkey] = set(z.namelist())
    ns, rest = model_ref.split(":", 1) if ":" in model_ref else ("minecraft", model_ref)
    entry = f"assets/{ns}/models/{rest}.json"
    data = None
    if entry in _JAR_NAMES[jkey]:
        data = json.loads(_JAR_ZIPS[jkey].read(entry))
    _JAR_MODELS[key] = data
    return data


def resolve_from_jar(jar: Path, model_ref: str, depth: int = 0) -> dict:
    """从 jar 里按 `create:block/x` 读取模型，并**展开 parent 链与 children**。

    为什么必须展开：Create 大量家具/传动件用「只有 parent + textures」的薄模型，
    几何全在父模型里。例如
        andesite_encased_cogwheel -> parent: create:block/encased_cogwheel/block（4 个 elements）
    只读本层会得到 elements=0，转出来的 bbmodel 是空壳（实测踩过）。
    """
    if depth > 12 or not model_ref:
        return {"elements": [], "textures": {}}
    data = jar_model(jar, model_ref)
    if data is None:
        # 原版模型（minecraft:block/cube_all 等）不在 Create jar 里，交给调用方合成
        return {"elements": [], "textures": {}}

    elements = list(data.get("elements") or [])
    textures = dict(data.get("textures") or {})
    # texture_size 可能只写在几何层（子层薄模型没有），必须往下传
    texture_size = data.get("texture_size")

    # children：子模型自带 elements
    children = data.get("children")
    if isinstance(children, dict):
        for child in children.values():
            if isinstance(child, dict):
                elements += child.get("elements") or []
                textures = {**child.get("textures", {}), **textures}
            elif isinstance(child, str):
                sub = resolve_from_jar(jar, child, depth + 1)
                elements += sub["elements"]
                textures = {**sub["textures"], **textures}
                texture_size = texture_size or sub.get("texture_size")

    # parent：几何继承（子层 textures 覆盖父层同名槽位）
    parent = data.get("parent")
    if parent:
        sub = resolve_from_jar(jar, parent, depth + 1)
        if not elements:
            elements = sub["elements"]
        else:
            elements += sub["elements"]
        textures = {**sub["textures"], **textures}
        texture_size = texture_size or sub.get("texture_size")

    return {"elements": elements, "textures": textures,
            "texture_size": data.get("texture_size") or texture_size or [16, 16]}


def data_uri(png: Path) -> str | None:
    if not png.is_file():
        return None
    b64 = base64.b64encode(png.read_bytes()).decode("ascii")
    return f"data:image/png;base64,{b64}"


def png_size(png: Path) -> tuple[int, int] | None:
    """读 PNG 头拿真实像素尺寸（模型声明的 texture_size 与贴图实际尺寸常不一致）。"""
    if not png.is_file():
        return None
    head = png.read_bytes()[:24]
    if head[:8] != b"\x89PNG\r\n\x1a\n":
        return None
    return int.from_bytes(head[16:20], "big"), int.from_bytes(head[20:24], "big")


def _missing_png(size: int = 16) -> tuple[str, int, int]:
    """生成一张洋红/黑棋盘占位贴图：贴图真找不到时用它，而不是把整个面删掉。

    删面会让模型出现「部分面空白」，比一块显眼的占位色更难定位问题。
    """
    from PIL import Image, ImageDraw

    im = Image.new("RGBA", (size, size), (0, 0, 0, 255))
    d = ImageDraw.Draw(im)
    half = size // 2
    for gx in range(2):
        for gy in range(2):
            if (gx + gy) % 2 == 0:
                d.rectangle([gx * half, gy * half, gx * half + half - 1, gy * half + half - 1],
                            fill=(255, 0, 220, 255))
    buf = io.BytesIO()
    im.save(buf, format="PNG")
    return "data:image/png;base64," + base64.b64encode(buf.getvalue()).decode("ascii"), size, size


def find_png(ns: str, rest: str, tex_dir: Path) -> Path | None:
    """按完整相对路径找贴图。

    必须带子目录：Create 大量贴图在 `textures/block/palettes/...`、
    `textures/block/encased_cogwheel/...` 这类子目录里，只取文件名会全部找不到，
    进而把整面丢掉（实测 11583 面里丢了 4813 面）。
    """
    if ns == "minecraft":
        for base in VANILLA_DIRS:
            p = base / "assets" / ns / "textures" / f"{rest}.png"
            if p.is_file():
                return p
        return None
    tex_root = tex_dir.parent  # .../assets/create/textures
    cands = [tex_root / f"{rest}.png", tex_dir / f"{rest.split('/')[-1]}.png"]
    for c in cands:
        if c.is_file():
            return c
    return None


def resolve_slot(tex_raw: dict, slot: str, depth: int = 0) -> str | None:
    """顺着 `#other` 引用链解到真实贴图路径。

    Java 模型里大量槽位不是直接路径而是引用，例如
        "0": "create:block/gearbox", "5": "#0", "particle": "#side"
    只认直接路径的话，这些面会被当成没贴图而丢掉。
    """
    if depth > 8:
        return None
    val = tex_raw.get(slot)
    if not isinstance(val, str):
        return None
    if val.startswith("#"):
        return resolve_slot(tex_raw, val[1:], depth + 1)
    # 不带命名空间的资源位置默认属于 minecraft（Java 规范）。Create 的原版派生模型
    # 常这么写，例如 "edge": "block/iron_bars"、"0": "block/piston_top"。
    # 早期版本这里直接返回 None，导致 experience_block / mechanical_piston/head /
    # copycat_panel/bars 这几个模型整块被丢掉（转出来 cube=0）。
    return val if ":" in val else f"minecraft:{val}"


def build(model: dict, name: str, tex_dir: Path) -> dict:
    tex_raw = model.get("textures") or {}
    tex_size = model.get("texture_size") or [16, 16]

    # create: 与 minecraft: 的贴图都内嵌；找不到时用棋盘占位并记进 missing_textures
    slot_to_index: dict[str, int] = {}
    textures: list[dict] = []
    missing_textures: list[str] = []
    for slot, _val in tex_raw.items():
        val = resolve_slot(tex_raw, slot)
        if not val:
            continue
        ns, rest = val.split(":", 1)
        fname = rest.split("/")[-1]
        png = find_png(ns, rest, tex_dir)
        if png is None:
            uri, w, h = _missing_png()
            missing_textures.append(f"{val}")
            real = (w, h)
        else:
            uri = data_uri(png)
            real = png_size(png) or (tex_size[0], tex_size[1])
        slot_to_index[slot] = len(textures)
        textures.append({
            "name": f"{fname}.png",
            "path": "",
            "folder": "",
            "namespace": "",
            "id": str(len(textures)),
            "group": "",
            # width/height = 贴图实际像素；uv_width/uv_height = 模型 UV 所在空间。
            # Java 模型的 uv 恒为 16 空间（0..16 铺满整张贴图），与 texture_size 无关：
            # texture_size 只声明主贴图像素（Create 常写 32），而同一模型的 uv 仍写在
            # 0..16 内（实测 cogwheel / large_cogwheel / millstone 全部 max(uv)=16），
            # 拿 texture_size 当 uv 空间会让 BetterModel 把 uv 缩半，端面采到透明区。
            "width": real[0],
            "height": real[1],
            "uv_width": 16,
            "uv_height": 16,
            "particle": False,
            "use_as_default": len(textures) == 0,
            "layers_enabled": False,
            "sync_to_project": "",
            "render_mode": "default",
            "render_sides": "auto",
            "pbr_channel": "color",
            "frame_time": 1,
            "frame_order_type": "loop",
            "frame_order": "",
            "frame_interpolate": False,
            "visible": True,
            "internal": True,
            "saved": False,
            "uuid": stable_uuid(f"tex:{fname}"),
            "source": uri,
        })

    elements: list[dict] = []
    cube_uuids: list[str] = []
    for idx, el in enumerate(model.get("elements") or []):
        fr = el.get("from") or [0, 0, 0]
        to = el.get("to") or [16, 16, 16]
        # Java 允许 from > to，统一取正
        lo = [min(float(fr[i]), float(to[i])) - 8.0 for i in range(3)]
        hi = [max(float(fr[i]), float(to[i])) - 8.0 for i in range(3)]

        faces: dict[str, dict] = {}
        for fname in FACES:
            f = (el.get("faces") or {}).get(fname)
            if not isinstance(f, dict):
                continue
            tex = f.get("texture")
            if not isinstance(tex, str) or not tex.startswith("#"):
                continue
            slot = tex[1:]
            if slot not in slot_to_index:
                continue
            uv = f.get("uv")
            if not isinstance(uv, list) or len(uv) != 4:
                # Java 模型允许面不写 uv —— 语义就是「铺满整张贴图」。原版 cube_all 系
                # 以及 Create 抄它的模型（如 experience_block）都不写 uv。早期版本直接
                # 跳过这种面，结果整个模型变成空壳（cube=0）。
                uv = [0.0, 0.0, 16.0, 16.0]
            faces[fname] = {
                "uv": [float(x) for x in uv],
                "texture": slot_to_index[slot],
                "rotation": float(f.get("rotation", 0)),
            }
        if not faces:
            continue

        # 补齐缺失的五个面（退化面）。
        #
        # 为什么必须补：BetterModel 3.5.1 的 BlueprintElement.Group.buildJson 会对
        # 每个元素的 north/east/south/west/up/down 逐一调 ModelUV.hasTexture()，
        # 取出 null 面时抛 NullPointerException，并且这个异常会让**整个模型 reload 失败**
        # （实测：570 个模型缺面，导致 /bettermodel reload 全盘失败，连正确的齿轮模型
        # 都加载不出来，表现为"齿轮不转")。
        #
        # Java 侧允许面缺省（语义是不渲染该面），但 bbmodel 侧不支持 null 面，
        # 所以这里用「UV 收缩成一个点」的退化面占位：面积为零 → 不可见，
        # 视觉上等价于 Java 的"不渲染"，同时让 BM 解析器拿到合法的 uv/texture。
        if len(faces) < 6:
            any_face = next(iter(faces.values()))
            opaque = {"uv": [any_face["uv"][0], any_face["uv"][1],
                             any_face["uv"][0], any_face["uv"][1]],
                      "texture": any_face["texture"], "rotation": 0.0}
            for fname in FACES:
                if fname not in faces:
                    faces[fname] = dict(opaque)

        cu = stable_uuid(f"cube:{name}:{idx}")
        cube = {
            "name": el.get("name") or f"part_{idx}",
            "box_uv": False,
            "render_order": "default",
            "locked": False,
            "allow_mirror_modeling": True,
            "from": lo,
            "to": hi,
            "autouv": 0,
            "color": 0,
            "origin": [0, 0, 0],
            "faces": faces,
            "type": "cube",
            "uuid": cu,
        }
        rot = el.get("rotation")
        if isinstance(rot, dict):
            axis = rot.get("axis", "y")
            angle = float(rot.get("angle", 0))
            o = rot.get("origin") or [8, 8, 8]
            # cube.rotation 必须是 [x, y, z] 数组（BBModel/BM 均如此），写成对象会解析失败
            cube["origin"] = [float(o[i]) - 8.0 for i in range(3)]
            cube["rotation"] = [
                angle if axis == "x" else 0,
                angle if axis == "y" else 0,
                angle if axis == "z" else 0,
            ]
            cube["rescale"] = bool(rot.get("rescale", False))
        elements.append(cube)
        cube_uuids.append(cu)

    root_uuid = stable_uuid(f"group:{name}")
    group = {
        "uuid": root_uuid,
        "export": True,
        "locked": False,
        "origin": [0, 0, 0],
        "rotation": [0, 0, 0],
        "color": 0,
        "name": name,
        "children": cube_uuids,
        "reset": False,
        "shade": True,
        "mirror_uv": False,
        "selected": False,
        "visibility": True,
        "autouv": 0,
        "isOpen": True,
        "primary_selection": False,
    }

    return {
        "meta": {"format_version": "5.0", "model_format": "free", "box_uv": False},
        "name": name,
        "model_identifier": name,
        "visible_box": [1, 1, 0],
        "variable_placeholders": "",
        "variable_placeholder_buttons": [],
        "timeline_setups": [],
        "unhandled_root_fields": {},
        # resolution = uv 所在空间，恒为 16（与 uv_width/uv_height 一致）；贴图像素另存
        "resolution": {"width": 16, "height": 16},
        "elements": elements,
        "groups": [group],
        "outliner": [{"uuid": root_uuid, "isOpen": True, "children": cube_uuids}],
        "textures": textures,
        "animations": [],
    }, missing_textures


def rotate_cubes(bb: dict, axis: str, degrees: float) -> None:
    """把全部 cube 的顶点绕模型中心（bbmodel 原点 0,0,0）旋转。

    用途：齿轮/传动杆在 Create 里有 axis=x/y/z 三个朝向。
    bettermodel 没有"整个模型旋转"的字段，所以直接把旋转**烘焙进顶点坐标**。

    Java 模型的轴沿 Y；要让轴沿 X 就绕 Z 转 90°，要让轴沿 Z 就绕 X 转 90°。
    """
    import math
    rad = math.radians(degrees)
    cos_v, sin_v = math.cos(rad), math.sin(rad)

    def rot(p: list[float]) -> list[float]:
        x, y, z = p
        if axis == "x":
            return [x, y * cos_v - z * sin_v, y * sin_v + z * cos_v]
        if axis == "y":
            return [x * cos_v + z * sin_v, y, -x * sin_v + z * cos_v]
        return [x * cos_v - y * sin_v, x * sin_v + y * cos_v, z]

    for cube in bb["elements"]:
        cube["from"] = rot(cube["from"])
        cube["to"] = rot(cube["to"])
        # 旋转后 from/to 可能不再满足 from < to，逐轴归一化
        lo = [min(cube["from"][i], cube["to"][i]) for i in range(3)]
        hi = [max(cube["from"][i], cube["to"][i]) for i in range(3)]
        cube["from"], cube["to"] = lo, hi
        if "rotation" in cube:
            cube["rotation"] = rot(cube["rotation"])


def add_spin(bb: dict, clip: str, axis: str = "y", length: float = 2.0,
             degrees: float = 360.0) -> None:
    """给根骨骼加整圈旋转 clip；LOOP 播放即为连续旋转。"""
    root = bb["groups"][0]["uuid"]
    pts = []
    for t, deg in ((0.0, 0.0), (length, degrees)):
        pts.append({
            "channel": "rotation",
            "data_points": [{
                "x": str(deg if axis == "x" else 0),
                "y": str(deg if axis == "y" else 0),
                "z": str(deg if axis == "z" else 0),
            }],
            "uuid": stable_uuid(f"kf:{clip}:{t}"),
            "time": t,
            "color": -1,
            "interpolation": "linear",
        })
    bb["animations"].append({
        "uuid": stable_uuid(f"anim:{clip}"),
        "name": clip,
        "loop": "loop",
        "override": False,
        "length": length,
        "snapping": 24,
        "selected": False,
        "group_name": bb["name"],
        "anim_time_update": "",
        "blend_weight": "",
        "start_delay": "",
        "loop_delay": "",
        "animators": {
            root: {
                "name": bb["groups"][0]["name"],
                "type": "bone",
                "rotation_global": False,
                "quaternion_interpolation": False,
                "keyframes": pts,
            }
        },
    })


def lint_uv_visibility(bb: dict) -> list[str]:
    """检出「面还在、但采样全落在贴图透明处」的面 —— 在游戏里就是破洞/透视。

    为什么必须查：BetterModel 把 bbmodel 转成资源包 item model 时，uv 的换算基准
    见 `BlueprintTexture.resolution(modelResolution)`（3.6.0 字节码）：

        有 uv_size 且 模型分辨率 != 贴图声明尺寸  →  以 (uv_width, uv_height) 为基准
        否则（没写 uv_size，或分辨率恰好等于贴图声明尺寸）→ 以模型分辨率为基准

    然后 `ModelUV.toJson` 把 uv 除以 (基准/16)，`Float4.isValid` 要求结果落在 0..16，
    不合法就**丢掉这个面**。客户端再按 0..16 铺满整张贴图取样。

    所以一旦 uv_width 与 uv 实际所在的空间不符（例如 16 空间的 uv 被声明成 32），
    uv 会被整体缩半，端面就从贴图中心缩到左上角，采到轴线贴图那片透明区 ——
    create_cogwheel / create_large_cogwheel / create_millstone 的轴端面正是这么丢的。

    这里同时报两类：
      [丢面] uv 换算后越界（BetterModel 会直接丢弃）
      [不可见] 换算后取样区域全是透明像素（面存在但看不见 = 破洞）
    """
    import io as _io

    from PIL import Image

    res = bb.get("resolution") or {"width": 16, "height": 16}
    textures = bb.get("textures") or []
    info: list[dict] = []
    for t in textures:
        src = str(t.get("source") or "")
        img = None
        if src.startswith("data:image/"):
            try:
                img = Image.open(_io.BytesIO(base64.b64decode(src.split(",", 1)[1]))).convert("RGBA")
            except Exception:
                img = None
        info.append({
            "name": t.get("name"),
            "img": img,
            "w": int(t.get("width") or (img.size[0] if img else res["width"])),
            "h": int(t.get("height") or (img.size[1] if img else res["height"])),
            "uw": int(t.get("uv_width") or 0),
            "uh": int(t.get("uv_height") or 0),
        })

    problems: list[str] = []
    for c in bb.get("elements") or []:
        if c.get("type") == "mesh":
            continue  # 网格是逐顶点 uv，不走这套换算
        for fname, f in (c.get("faces") or {}).items():
            uv = f.get("uv")
            idx = f.get("texture")
            if not isinstance(uv, (list, tuple)) or len(uv) != 4:
                continue
            if not isinstance(idx, int) or not (0 <= idx < len(info)):
                continue
            tex = info[idx]
            if tex["uw"] > 0 and tex["uh"] > 0:
                if res["width"] == tex["w"] and res["height"] == tex["h"]:
                    base_w, base_h = res["width"], res["height"]
                else:
                    base_w, base_h = tex["uw"], tex["uh"]
            else:
                base_w, base_h = res["width"], res["height"]

            scaled = [uv[0] / (base_w / 16.0), uv[1] / (base_h / 16.0),
                      uv[2] / (base_w / 16.0), uv[3] / (base_h / 16.0)]
            if not all(-1e-6 <= v <= 16 + 1e-6 for v in scaled):
                problems.append(
                    f"{c.get('name')}.{fname} 会被 BetterModel 丢面：uv{list(uv)} 按 "
                    f"{base_w}x{base_h} 基准换算后为 {[round(v, 2) for v in scaled]}，超出 0..16"
                    f"（贴图 {tex['name']} 声明 {tex['w']}x{tex['h']} / uv空间 "
                    f"{tex['uw']}x{tex['uh']} / 模型分辨率 {res['width']}x{res['height']}）"
                )
                continue
            img = tex["img"]
            if img is None:
                continue
            iw, ih = img.size
            px1 = int(round(min(scaled[0], scaled[2]) * iw / 16.0))
            px2 = int(round(max(scaled[0], scaled[2]) * iw / 16.0))
            py1 = int(round(min(scaled[1], scaled[3]) * ih / 16.0))
            py2 = int(round(max(scaled[1], scaled[3]) * ih / 16.0))
            if px1 == px2:
                px2 = px1 + 1
            if py1 == py2:
                py2 = py1 + 1
            total = opaque = 0
            for y in range(max(0, py1), min(py2, ih)):
                for x in range(max(0, px1), min(px2, iw)):
                    total += 1
                    if img.getpixel((x, y))[3] > 0:
                        opaque += 1
            if total and opaque == 0:
                problems.append(
                    f"{c.get('name')}.{fname} 不可见：uv{list(uv)} 换算后取样 "
                    f"{tex['name']} 的 px({px1},{py1})-({px2},{py2}) 全是透明像素"
                    f"（uv空间 {tex['uw']}x{tex['uh']} / 贴图实际 {iw}x{ih}）"
                )
    return problems


def lint(path: Path) -> int:
    bb = json.loads(path.read_text(encoding="utf-8"))
    problems: list[str] = []

    for key in ("meta", "resolution", "elements", "groups", "outliner", "textures", "animations"):
        if key not in bb:
            problems.append(f"缺顶层字段 {key}")

    tex_count = len(bb.get("textures") or [])
    for c in bb.get("elements") or []:
        if c.get("type") == "mesh":
            # OBJ 网格没有 from/to：只查顶点引用与贴图索引。不做 -16..32 越界检查，
            # 那是 Java 方块模型的限制，水车等网格本来就超出单格（上游 obj 即如此）。
            verts = c.get("vertices") or {}
            for fk, f in (c.get("faces") or {}).items():
                if any(v not in verts for v in f.get("vertices") or []):
                    problems.append(f"{c.get('name')}.{fk} 引用了不存在的顶点")
                t = f.get("texture")
                if not isinstance(t, int) or not (0 <= t < tex_count):
                    problems.append(f"{c.get('name')}.{fk} texture 索引非法 {t}")
            continue
        for axis_i, axis in enumerate("xyz"):
            lo, hi = c["from"][axis_i], c["to"][axis_i]
            if lo < -16 or hi > 32:
                problems.append(f"{c.get('name')} {axis} 越界 {lo:.2f}..{hi:.2f}")
            for fname, f in (c.get("faces") or {}).items():
                if not isinstance(f.get("texture"), int):
                    problems.append(f"{c.get('name')}.{fname} texture 必须是索引整数")
                elif not (0 <= f["texture"] < tex_count):
                    problems.append(f"{c.get('name')}.{fname} texture 索引越界 {f['texture']}")

    problems.extend(lint_uv_visibility(bb))


    for t in bb.get("textures") or []:
        if not str(t.get("source", "")).startswith("data:image/"):
            problems.append(f"贴图 {t.get('name')} 缺 data URI")

    for a in bb.get("animations") or []:
        for bone_uuid, animator in (a.get("animators") or {}).items():
            if bone_uuid not in {g["uuid"] for g in bb.get("groups") or []}:
                problems.append(f"动画 {a.get('name')} 的 animator 指向未知骨骼")
            for kf in animator.get("keyframes") or []:
                for dp in kf.get("data_points") or []:
                    if not all(isinstance(dp.get(k), str) for k in "xyz"):
                        problems.append(f"动画 {a.get('name')} data_points 必须是字符串")

    print(f"cubes {len(bb.get('elements') or [])} / textures {tex_count} / "
          f"groups {len(bb.get('groups') or [])} / animations {len(bb.get('animations') or [])}")
    if problems:
        print(f"问题 {len(problems)}")
        for p in problems:
            print("  -", p)
        return 1
    print("lint 通过")
    return 0


# ============================================================ 批量模式（--all-blocks）
#
# 目标：把 create_manifest.json 里出现过的**所有**方块模型引用一次性转成
# models/*.bbmodel，供 BetterModel 读取。
#
# 判断依据（实测 build/create_manifest.json，1459 个去重引用）：
#   1. 模型自己的 JSON 有 elements            -> 直接转
#   2. 几何在 Create 的父模型里（薄模型）      -> resolve_from_jar 展开后就有
#   3. 几何在原版父模型里（cube_all/cube_column/…）-> 本文件按约定合成
#   4. 原版台阶/楼梯/墙/玻璃板模板             -> 跳过（不是本批的几何）
#   5. OBJ（neoforge:obj loader）             -> 跳过（obj_to_panes_json.py 已处理）
#   6. 整条链都没有 elements                   -> 跳过（几何由方块实体渲染）
#
# 踩过的坑：
#   * 原版 `cube_all` 的 JSON **不写 uv**，而本文件的 build() 会丢弃没有 uv 的面。
#     所以合成几何时必须显式写满六面 uv，否则转出来 cube=0（空壳）。
#   * 薄模型的 `texture_size` 只写在几何层，合成路径同样要从展开链里继承。
#   * 命名冲突：models/ 下已有 50 个手调产物（齿轮 / OBJ 零件），其中 8 个与本批
#     模型同名（cogwheel、shaft、gearbox 系）。一律**不覆盖**，跳过并记录。

MANIFEST = ROOT / "build" / "create_manifest.json"
OUT_DIR = ROOT / "models"
REPORT_PATH = ROOT / "build" / "model_conversion_report.md"

# 原版形状模板：几何是台阶/楼梯/墙/玻璃板，Create 只是换贴图 —— 本批不处理
SKIP_VANILLA_SHAPES = {
    "minecraft:block/slab",
    "minecraft:block/slab_top",
    "minecraft:block/stairs",
    "minecraft:block/inner_stairs",
    "minecraft:block/outer_stairs",
    "minecraft:block/template_wall_post",
    "minecraft:block/template_wall_side",
    "minecraft:block/template_wall_side_tall",
    "minecraft:block/template_glass_pane_noside",
    "minecraft:block/template_glass_pane_noside_alt",
    "minecraft:block/template_glass_pane_post",
    "minecraft:block/template_glass_pane_side",
    "minecraft:block/template_glass_pane_side_alt",
}

# 显式跳过的父模型 -> 原因
EXPLICIT_SKIP_PARENTS = {
    "minecraft:block/air": "空模型（air），无几何",
    "minecraft:block/lectern": "几何过于复杂，超出本批范围（记录待人工处理）",
    "minecraft:block/block": "原版基类模型，本身没有 elements（几何由方块实体渲染）",
}

# 能按约定合成几何的原版父模型 -> 六个面各自用哪个槽位角色
SYNTH_PARENT_ROLES: dict[str, dict[str, str]] = {
    "minecraft:block/cube_all": {f: "all" for f in FACES},
    "minecraft:block/cube_column": {
        "up": "end", "down": "end",
        "north": "side", "south": "side", "east": "side", "west": "side",
    },
    # 横置柱：柱轴沿 X，端面变成东/西面（与原版 cube_column_horizontal 一致）
    "minecraft:block/cube_column_horizontal": {
        "east": "end", "west": "end",
        "up": "side", "down": "side", "north": "side", "south": "side",
    },
    "minecraft:block/cube_bottom_top": {
        "up": "top", "down": "bottom",
        "north": "side", "south": "side", "east": "side", "west": "side",
    },
}

# 「尽力取槽位」的候选键名（按优先级）。都取不到时退到 textures 里第一个
# 能解析出真实贴图的非 particle 键 —— 原版键名不是所有 Create 模型都遵守。
ROLE_FALLBACK: dict[str, list[str]] = {
    "all": ["all"],
    "end": ["end", "top", "all", "side"],
    "side": ["side", "all", "end", "top", "bottom"],
    "top": ["top", "end", "all", "side"],
    "bottom": ["bottom", "end", "all", "side"],
}


def norm_parent(parent: str) -> str:
    """`block/block` 这类无命名空间的父模型按 minecraft 处理。"""
    return parent if ":" in parent else f"minecraft:{parent}"


def stable_name(ref: str) -> str:
    """模型引用 -> 稳定文件名：`create:block/copycat_base/panel` -> `create_copycat_base_panel`。"""
    ns, rest = ref.split(":", 1) if ":" in ref else ("minecraft", ref)
    parts = [p for p in rest.split("/") if p]
    if parts and parts[0] in ("block", "blocks"):
        parts = parts[1:]
    return ns + "_" + "_".join(parts)


def probe(jar: Path, ref: str) -> dict:
    """沿 parent 链探测：是否 OBJ、链上有没有 elements、末端是非原版父模型。

    jar 里读不到的模型就是原版模型（minecraft:block/*），链条在那里终止。
    """
    cur: str | None = ref
    seen = 0
    has_elements = False
    is_obj = False
    while cur and seen < 14:
        data = jar_model(jar, cur)
        if data is None:
            break
        seen += 1
        if "obj" in str(data.get("loader", "")).lower():
            is_obj = True
            break
        if data.get("elements"):
            has_elements = True
            break
        cur = data.get("parent")
    return {
        "tail": norm_parent(cur) if cur else None,
        "obj": is_obj,
        "has_elements": has_elements,
    }


def pick_slot(tex_raw: dict, roles: list[str]) -> str | None:
    """尽力取槽位：先按父模型约定的键名找，取不到再用第一个可解析的非 particle 键。"""
    for key in roles:
        if key in tex_raw and resolve_slot(tex_raw, key):
            return key
    for key in tex_raw:
        if key == "particle":
            continue
        if resolve_slot(tex_raw, key):
            return key
    return None


def _face_uv(parent: str, fname: str) -> list[float]:
    """原版模板的 uv：cube_column / cube_bottom_top 把西面水平镜像，让贴图绕方块连续。

    cube_all 不镜像（原版 cube_all 根本不写 uv，等价于每个面都是正放的全展开）。
    """
    if parent == "minecraft:block/cube_all":
        return [0.0, 0.0, 16.0, 16.0]
    return [16.0, 0.0, 0.0, 16.0] if fname == "west" else [0.0, 0.0, 16.0, 16.0]


def synth_elements(parent: str, tex_raw: dict) -> list[dict] | None:
    """按原版父模型的约定合成 16³ 立方体几何。

    只用于「JSON 里没有 elements、几何完全来自原版 cube_* 模板」的模型。
    uv 必须显式给出 —— 原版 cube_all 不写 uv，而 build() 会丢掉没有 uv 的面。
    """
    roles = SYNTH_PARENT_ROLES[parent]
    faces: dict[str, dict] = {}
    picked: dict[str, str | None] = {}
    for fname in FACES:
        role = roles[fname]
        if role not in picked:
            picked[role] = pick_slot(tex_raw, ROLE_FALLBACK.get(role, [role]))
        slot = picked[role]
        if not slot:
            continue
        faces[fname] = {
            "uv": _face_uv(parent, fname),
            "texture": f"#{slot}",
            "cullface": fname,
        }
    if not faces:
        return None
    return [{
        "name": f"synth_{parent.rsplit('/', 1)[-1]}",
        "from": [0, 0, 0],
        "to": [16, 16, 16],
        "faces": faces,
    }]


def classify(jar: Path, ref: str) -> dict:
    """归类单个模型引用。返回 {"kind": convert|skip|fail, ...}。"""
    info = probe(jar, ref)
    if info["obj"]:
        return {"kind": "skip", "reason": "obj", "via": None,
                "detail": "OBJ 模型（已由 obj_to_panes_json.py 处理）"}
    if info["has_elements"]:
        return {"kind": "convert", "via": "direct", "detail": ""}
    tail = info["tail"]
    if tail in SKIP_VANILLA_SHAPES:
        return {"kind": "skip", "reason": "shape", "via": None,
                "detail": f"原版形状模板 {tail}（台阶/楼梯/墙/玻璃板）"}
    if tail in EXPLICIT_SKIP_PARENTS:
        return {"kind": "skip", "reason": "no_geometry", "via": None,
                "detail": f"{EXPLICIT_SKIP_PARENTS[tail]} <- {tail}"}
    if tail in SYNTH_PARENT_ROLES:
        return {"kind": "convert", "via": "synth", "detail": tail}
    if tail is None:
        return {"kind": "skip", "reason": "no_geometry", "via": None,
                "detail": "整条 parent 链都没有 elements（几何由方块实体渲染）"}
    return {"kind": "fail", "reason": "unknown_parent", "via": None,
            "detail": f"未知父模型 {tail}"}


def run_all_blocks(args) -> int:
    jar = Path(args.jar)
    tex_dir = Path(args.tex_dir)
    out_dir = Path(args.out_dir)
    report_path = Path(args.report) if args.report else None

    if not MANIFEST.is_file():
        print(f"找不到清单 {MANIFEST}", file=sys.stderr)
        return 2
    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))

    refs: list[str] = []
    seen_ref: set[str] = set()
    for block in (manifest.get("blocks") or {}).values():
        for ref in block.get("models") or []:
            if ref not in seen_ref:
                seen_ref.add(ref)
                refs.append(ref)
    refs.sort()

    existing = {p.stem for p in out_dir.glob("*.bbmodel")} if out_dir.is_dir() else set()
    # --force：允许覆盖同名产物。用于修好转换器后重新生成整批（例如补退化面那次）。
    # 覆盖前会先把整个 models/ 备份到 build/models-backup-<时间戳>，
    # 避免误伤手工精调的齿轮 / OBJ 零件。
    force = bool(getattr(args, "force", False))
    if force and existing:
        import shutil
        from datetime import datetime
        stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
        backup = ROOT / "build" / f"models-backup-{stamp}"
        backup.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(out_dir, backup)
        print(f"已备份 models/ → {backup}")
    used_names: dict[str, str] = {} if force else {n: "<models/ 已有文件>" for n in existing}

    rows: list[dict] = []
    for ref in refs:
        name = stable_name(ref)
        row = {"ref": ref, "name": name, "cubes": 0, "textures": 0, "missing": []}
        cls = classify(jar, ref)
        row.update(cls)

        if cls["kind"] == "convert" and name in used_names:
            row.update({"kind": "skip", "reason": "collision",
                        "detail": f"目标名 {name}.bbmodel 已被 {used_names[name]} 占用，不覆盖"})
        if row["kind"] == "convert":
            try:
                if cls["via"] == "synth":
                    base = resolve_from_jar(jar, ref)
                    elements = synth_elements(cls["detail"], base.get("textures") or {})
                    if elements is None:
                        row.update({"kind": "fail", "reason": "no_texture_slot",
                                    "detail": "父模型约定的槽位与 textles 都对不上，无可合成贴图"})
                    model = {"elements": elements or [],
                             "textures": base.get("textures") or {},
                             "texture_size": base.get("texture_size") or [16, 16]}
                else:
                    model = resolve_from_jar(jar, ref)
                if row["kind"] == "convert":
                    bb, missing = build(model, name, tex_dir)
                    if not bb["elements"]:
                        row.update({"kind": "fail", "reason": "no_cube",
                                    "detail": "展开后仍无有效面（贴图槽位或 uv 缺失）"})
                    else:
                        row["cubes"] = len(bb["elements"])
                        row["textures"] = len(bb["textures"])
                        row["missing"] = missing
                        if not args.dry_run:
                            out_dir.mkdir(parents=True, exist_ok=True)
                            (out_dir / f"{name}.bbmodel").write_text(
                                json.dumps(bb, ensure_ascii=False), encoding="utf-8")
                        used_names[name] = ref
            except Exception as exc:  # 单个模型炸掉不该拖垮整批
                row.update({"kind": "fail", "reason": "exception", "detail": f"{type(exc).__name__}: {exc}"})
        rows.append(row)

    stats = summarize(rows, refs)
    print_stats(stats, args.dry_run)
    if report_path and not args.dry_run:
        write_report(report_path, stats, rows, args)
        print(f"报告已写入 {report_path}")
    return 0


def summarize(rows: list[dict], refs: list[str]) -> dict:
    conv = [r for r in rows if r["kind"] == "convert"]
    skip = [r for r in rows if r["kind"] == "skip"]
    fail = [r for r in rows if r["kind"] == "fail"]

    def bucket(items: list[dict], key: str) -> dict[str, list[dict]]:
        out: dict[str, list[dict]] = {}
        for it in items:
            out.setdefault(it[key], []).append(it)
        return out

    return {
        "total": len(refs),
        "conv": conv,
        "conv_direct": [r for r in conv if r["via"] == "direct"],
        "conv_synth": [r for r in conv if r["via"] == "synth"],
        "skip": skip,
        "skip_by": bucket(skip, "reason"),
        "fail": fail,
        "fail_by": bucket(fail, "reason"),
        "cubes": sum(r["cubes"] for r in conv),
        "textures": sum(r["textures"] for r in conv),
        "missing_models": [r for r in conv if r["missing"]],
    }


SKIP_LABELS = {
    "shape": "原版形状模板（台阶/楼梯/墙/玻璃板）",
    "obj": "OBJ 模型（已单独转换）",
    "no_geometry": "无几何（空模型 / 几何由方块实体渲染）",
    "collision": "命名冲突（不覆盖已有 bbmodel）",
}
FAIL_LABELS = {
    "no_texture_slot": "槽位不可解析",
    "no_cube": "转换后无有效面",
    "unknown_parent": "未知父模型",
    "exception": "异常",
}


def print_stats(stats: dict, dry_run: bool) -> None:
    total = stats["total"]
    print(f"{'[dry-run] ' if dry_run else ''}模型引用（去重）{total}")
    print(f"  可转 {len(stats['conv'])}：直接 {len(stats['conv_direct'])} / 父模型合成 {len(stats['conv_synth'])}")
    print(f"  跳过 {len(stats['skip'])}：")
    for reason, items in sorted(stats["skip_by"].items(), key=lambda kv: -len(kv[1])):
        print(f"    - {SKIP_LABELS.get(reason, reason)}: {len(items)}")
    print(f"  失败 {len(stats['fail'])}：")
    for reason, items in sorted(stats["fail_by"].items(), key=lambda kv: -len(kv[1])):
        print(f"    - {FAIL_LABELS.get(reason, reason)}: {len(items)}")
        for it in items[:8]:
            print(f"        {it['ref']} :: {it['detail']}")
    if stats["conv"]:
        print(f"  产物合计 cubes {stats['cubes']} / textures {stats['textures']}"
              f" / 平均 {stats['cubes'] / len(stats['conv']):.2f} cube 每模型")
    print(f"  含缺失贴图（洋红棋盘占位）的模型 {len(stats['missing_models'])}")


def write_report(path: Path, stats: dict, rows: list[dict], args) -> None:
    from datetime import datetime

    total = stats["total"]

    def pct(n: int) -> str:
        return f"{n * 100.0 / total:.1f}%" if total else "-"

    lines: list[str] = []
    add = lines.append
    add("# Create 方块模型 → bbmodel 转换报告")
    add("")
    add(f"- 生成时间：{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}")
    add(f"- 脚本：`tools/java_model_to_bbmodel.py --all-blocks`")
    add(f"- 清单：`build/create_manifest.json`（blocks 的 models 列表去重）")
    add(f"- jar：`{args.jar}`")
    add(f"- 贴图目录：`{args.tex_dir}`（原版贴图另查 `{'E:/模型/output'}`）")
    add(f"- 产物目录：`{args.out_dir}`（静态模型，一律不生成动画）")
    add("")
    add("## 总览")
    add("")
    add("| 类别 | 数量 | 占比 |")
    add("| --- | ---: | ---: |")
    add(f"| 模型引用总数（去重） | {total} | 100.0% |")
    add(f"| 成功：直接转换（JSON 自带/父模型带 elements） | {len(stats['conv_direct'])} | {pct(len(stats['conv_direct']))} |")
    add(f"| 成功：父模型几何合成（原版 cube_* 模板） | {len(stats['conv_synth'])} | {pct(len(stats['conv_synth']))} |")
    add(f"| 跳过合计 | {len(stats['skip'])} | {pct(len(stats['skip']))} |")
    for reason, items in sorted(stats["skip_by"].items(), key=lambda kv: -len(kv[1])):
        add(f"| 　└ {SKIP_LABELS.get(reason, reason)} | {len(items)} | {pct(len(items))} |")
    add(f"| 失败合计 | {len(stats['fail'])} | {pct(len(stats['fail']))} |")
    for reason, items in sorted(stats["fail_by"].items(), key=lambda kv: -len(kv[1])):
        add(f"| 　└ {FAIL_LABELS.get(reason, reason)} | {len(items)} | {pct(len(items))} |")
    add("")
    add(f"产物共 {len(stats['conv'])} 个 bbmodel，合计 {stats['cubes']} 个 cube、"
        f"{stats['textures']} 张贴图（内嵌 base64）。")
    add("")

    def table(items: list[dict], with_via: bool) -> None:
        if with_via:
            add("| # | 模型引用 | 合成依据 | 产物 | elements | textures |")
            add("| ---: | --- | --- | --- | ---: | ---: |")
        else:
            add("| # | 模型引用 | 产物 | elements | textures |")
            add("| ---: | --- | --- | ---: | ---: |")
        for i, it in enumerate(items, 1):
            miss = " ⚠" if it["missing"] else ""
            if with_via:
                add(f"| {i} | `{it['ref']}` | `{it['detail']}` | `models/{it['name']}.bbmodel` | "
                    f"{it['cubes']} | {it['textures']}{miss} |")
            else:
                add(f"| {i} | `{it['ref']}` | `models/{it['name']}.bbmodel` | "
                    f"{it['cubes']} | {it['textures']}{miss} |")
        add("")

    add("## 成功：直接转换")
    add("")
    add("模型自己的 JSON（或 Create 的父模型）自带 elements，几何原样搬运。")
    add("")
    table(stats["conv_direct"], False)

    add("## 成功：父模型几何合成")
    add("")
    add("JSON 里只有 `parent` + `textures`，几何完全来自原版 cube_* 模板。"
        "下表「合成依据」是实际用到的原版父模型；这类产物的几何是**推导出来的**，"
        "建议人工抽查：几何本身正确（16³ 整方块），但若原版模板还有额外的 uv 旋转/镜像差异，"
        "本转换只按 `_face_uv()` 的规则近似（西面镜像，其余正放）。")
    add("")
    table(stats["conv_synth"], True)

    add("## 跳过的模型")
    add("")
    for reason, items in sorted(stats["skip_by"].items(), key=lambda kv: -len(kv[1])):
        add(f"### {SKIP_LABELS.get(reason, reason)}（{len(items)}）")
        add("")
        add("| # | 模型引用 | 说明 |")
        add("| ---: | --- | --- |")
        for i, it in enumerate(items, 1):
            add(f"| {i} | `{it['ref']}` | {it['detail']} |")
        add("")

    add("## 失败的模型")
    add("")
    if not stats["fail"]:
        add("无。")
        add("")
    else:
        for reason, items in sorted(stats["fail_by"].items(), key=lambda kv: -len(kv[1])):
            add(f"### {FAIL_LABELS.get(reason, reason)}（{len(items)}）")
            add("")
            add("| # | 模型引用 | 说明 |")
            add("| ---: | --- | --- |")
            for i, it in enumerate(items, 1):
                add(f"| {i} | `{it['ref']}` | {it['detail']} |")
            add("")

    add("## 贴图缺失（已用洋红棋盘占位）")
    add("")
    if not stats["missing_models"]:
        add("无。")
        add("")
    else:
        add(f"共 {len(stats['missing_models'])} 个产物含占位贴图（uv 正确，只是贴图文件找不到）。"
            "常见原因是原版贴图目录里没有该矿辞贴图，或贴图在 mod 的自定义 atlas 里。")
        add("")
        add("| 模型引用 | 缺失贴图 |")
        add("| --- | --- |")
        for it in stats["missing_models"]:
            uniq = sorted(set(it["missing"]))
            shown = ", ".join(f"`{m}`" for m in uniq[:6])
            if len(uniq) > 6:
                shown += f" …（共 {len(uniq)}）"
            add(f"| `{it['ref']}` | {shown} |")
        add("")

    add("## 复核建议")
    add("")
    add("```bash")
    add("# 渲染抽样模型，肉眼核对 uv/贴图")
    add("python tools/preview_bbmodel.py models/<name>.bbmodel --out build/preview/<name>.png")
    add("```")
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text("\n".join(lines), encoding="utf-8")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--model")
    ap.add_argument("--name")
    ap.add_argument("--out")
    ap.add_argument("--tex-dir",
                    default="craftengine/create/resourcepack/assets/create/textures/block")
    ap.add_argument("--clip", default="spin")
    ap.add_argument("--axis", default="y")
    ap.add_argument("--rotate-axis", default=None, choices=[None, "x", "y", "z"],
                    help="把整个模型绕该轴旋转 90°，用于生成 axis=x/z 的朝向变体")
    ap.add_argument("--resolve-parents", action="store_true",
                    help="从 jar 展开 parent 链与 children 取几何（薄模型必须开，否则 elements=0）")
    ap.add_argument("--jar", default=str(DEFAULT_JAR))
    ap.add_argument("--model-ref",
                    help="配合 --resolve-parents 使用，写 create:block/xxx（而不是文件路径）")
    ap.add_argument("--lint")
    ap.add_argument("--no-anim", action="store_true",
                    help="不加自转动画（静态方块模型用；齿轮类才需要）")
    # ---- 批量模式：manifest 里所有方块模型一次性转换（静态，不加动画） ----
    ap.add_argument("--all-blocks", action="store_true",
                    help="批量转换 build/create_manifest.json 里的所有方块模型到 models/")
    ap.add_argument("--out-dir", default=str(OUT_DIR), help="批量模式产物目录（默认 models/）")
    ap.add_argument("--report", default=str(REPORT_PATH),
                    help="批量模式报告路径；传空字符串则不写报告")
    ap.add_argument("--dry-run", action="store_true", help="只统计不写文件")
    ap.add_argument("--force", action="store_true",
                    help="覆盖同名产物（先自动备份 models/ 到 build/models-backup-<时间戳>）")
    ap.add_argument("--vanilla-dir", action="append", default=None,
                    help="额外的原版资源包根目录（用于找 minecraft:block/* 贴图），可重复")
    args = ap.parse_args()

    if args.vanilla_dir:
        VANILLA_DIRS.extend(Path(p) for p in args.vanilla_dir)

    if args.lint:
        return lint(Path(args.lint))
    if args.all_blocks:
        return run_all_blocks(args)
    if not (args.name and args.out):
        print("需要 --name --out（以及 --model 或 --model-ref）", file=sys.stderr)
        return 2

    if args.resolve_parents:
        if not args.model_ref:
            print("--resolve-parents 需要配套 --model-ref create:block/xxx", file=sys.stderr)
            return 2
        model = resolve_from_jar(Path(args.jar), args.model_ref)
        if not model.get("elements"):
            print(f"展开后仍无几何：{args.model_ref}", file=sys.stderr)
            return 3
    else:
        if not args.model:
            print("需要 --model <文件路径>", file=sys.stderr)
            return 2
        model = json.loads(Path(args.model).read_text(encoding="utf-8"))
    bb, missing = build(model, args.name, Path(args.tex_dir))
    if args.rotate_axis:
        rotate_cubes(bb, args.rotate_axis, 90.0)
    # 动画轴跟随模型朝向：模型转 90° 后，自转轴也要跟着转
    spin_axis = args.rotate_axis or args.axis
    if not args.no_anim:
        add_spin(bb, args.clip, axis=spin_axis)
    Path(args.out).write_text(json.dumps(bb, ensure_ascii=False), encoding="utf-8")
    print(f"written {args.out}: cubes={len(bb['elements'])} textures={len(bb['textures'])} "
          f"rotate={args.rotate_axis or '-'} spinAxis={spin_axis}")
    for m in missing:
        print(f"  ! 贴图缺失（已用洋红棋盘占位）：{m}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
