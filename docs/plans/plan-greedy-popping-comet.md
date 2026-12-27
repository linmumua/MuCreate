# 第 1 阶段执行计划：Create（机械动力）资源托管 + 动画验证

> 范围铁律：本阶段**只做**「下载解析 Create 资源包 → CraftEngine 托管 → BetterModel 动画验证」。
> **不实现**配方、掉落、动力/应力运算、机械联动、Ponder 手册、任何玩法逻辑。

---

## 0. 参数表（已确认 / 待确认）

| 参数 | 值 | 状态 | 依据 |
| --- | --- | --- | --- |
| Minecraft 版本 | Paper `26.3`（`world_version=5023`，`protocol=777`，资源包格式 `97.1`） | ✅ 已确认 | `paper-26.3-190.jar` 内 `version.json` 实测 |
| 加载器 / 服务端环境 | Paper（Bukkit 插件端），Java 26（Zulu 26.0.2） | ✅ 已确认 | `测试服/start.bat` + `java -version` 实测 |
| Create 模组版本 | `6.0.10+mc1.21.1`（NeoForge，`create-1.21.1-6.0.10.jar`，19,123,767 B） | ✅ 已确认 | Modrinth API `version?loaders=["neoforge"]` |
| CraftEngine 版本 | `craft-engine-paper-plugin-26.10-SNAPSHOT.jar`（部署目录 `version.txt` 记 `26.3`） | ✅ 已确认（部署态） | `测试服/plugins/` 实测 |
| BetterModel 版本 | `bettermodel-3.4.1-paper.jar` | ✅ 已确认（本地 jar） | `车万女仆/libs/` 实测 |
| 目标资源包命名空间 | `create` | ✅ 已确认 | 用户确认 |
| 版权策略 | 私有自用，直接嵌入上游资源，**不对外分发** | ✅ 已确认 | 用户确认 + Create LICENSE.md |
| CE 是否升级到 release | `[待确认]` | ⏳ | 本机是 SNAPSHOT，是否先升 release 由你定 |
| BetterModel 是否升级 | `[待确认]` | ⏳ | 本机只有 3.4.1-paper |
| Create 资源导入子集 | `[待确认]` | ⏳ | **必须**等 A1/A2 产出实测清单后再定，不在本计划内臆造 |
| 是否允许往测试服加桥接插件 | `[待确认]` | ⏳ | BetterModel 动画必须有调用方，见 §6 |

### 0.1 三个已核实、且会改变做法的事实

1. **Create 的 `assets/` 是 All Rights Reserved。**
   `LICENSE.md` 明确：代码 MIT，但 `./src/main/resources/assets/` 下所有文件「All Rights Reserved」。
   → 本计划按你选的「私有自用」执行：资源可落盘到本机私有服，**不得**打包分发/上架/公开仓库。
   文档与 `pack.yml` 的 `description` 会写明来源与「仅供私有验证」。此条为**硬约束**，不因后续推进而放宽。

2. **不能把 Create 资源包整包丢给 CE。**
   目标端资源包格式 `97.1`，Create 6.0.10 是 MC 1.21.1 时代产物（旧格式 + 旧 `models/item` 语义）。
   → 必须**逐资源导入**（贴图/方块模型/音效/语言），物品模型一律交给 CE 按目标版本重新生成。

3. **BetterModel 能承载「无实体锚点」的独立模型，且有公开 API 可验证。**
   `ModelRenderer.create(PlatformLocation)` → `DummyTracker`；`Tracker.animate(String, AnimationModifier, Runnable)`；
   `DummyTracker.location(PlatformLocation)`；`BetterModel.modelOrNull(String)`。
   → 齿轮/家具的旋转动画不必挂到载体生物上，可直接钉在本服世界坐标（这也是女仆项目里「手办」的做法）。

---

## 1. 目标工作区目录结构

```text
机械动力/
├─ .narrafork/plans/plan-greedy-popping-comet.md
├─ upstream/                     # 上游产物，不入库、不随包分发
│  ├─ create-1.21.1-6.0.10.jar
│  ├─ CREATE-LICENSE.md
│  └─ upstream.lock.json         # url + size + sha1 + 抓取时间
├─ build/                        # 解析产物（可重建，不入库）
│  ├─ create_files.txt           # jar 内 assets 全量路径
│  ├─ create_manifest.json       # 逐资源结构化清单
│  ├─ create_asset_report.md     # 人读报告：依赖图 / 共享贴图 / 动画贴图
│  └─ create_subset.json         # ★ 交接物：选定导入的 id + 依赖闭包
├─ craftengine/create/           # ★ CE 资源包本体
│  ├─ pack.yml
│  ├─ configuration/
│  │  ├─ items/{components,furniture,materials}.yml
│  │  ├─ blocks/{components,furniture}.yml
│  │  ├─ furniture/{components,furniture}.yml
│  │  ├─ categories.yml
│  │  ├─ lang.yml
│  │  └─ sounds.yml
│  └─ resourcepack/assets/create/
│     ├─ models/block/           # 只放从上游导入的方块模型
│     ├─ textures/{block,item}/
│     └─ sounds/
├─ models/                       # BetterModel .bbmodel 源 + 转换脚本产物
│  ├─ create_cogwheel.bbmodel
│  ├─ create_cuckoo_clock.bbmodel
│  └─ manifest.json
├─ plugin/                       # 最小桥接插件（仅动画验证）
│  ├─ build.gradle.kts
│  └─ src/main/{kotlin,resources}/
├─ tools/                        # Python 3.12 脚本，全部可重跑
│  ├─ fetch_create.py
│  ├─ verify_jar.py
│  ├─ extract_manifest.py
│  ├─ build_pack.py
│  ├─ java_model_to_bbmodel.py
│  └─ validate_pack.py
└─ docs/
   ├─ 01-资源清单.md
   ├─ 02-CE托管映射.md
   ├─ 03-动画与状态机.md
   └─ 04-验收清单.md
```

---

## 1.5 阶段 0 · 环境准备（执行任何 Agent 之前必须完成）

**当前缺口（实测）**：`E:\我的世界插件\测试服\plugins\` 里只有 CraftEngine / CustomCrops / CustomFishing / CustomNameplates / FarmersDelight / Muspace / spark，**没有 BetterModel**。
第 5 节的 `cp ... plugins/BetterModel/models/` 会在首步就失败，因此本阶段是硬前置。

### 1.5.1 可执行步骤

```bash
PLUGINS="/e/我的世界插件/测试服/plugins"

# 1) 安装 BetterModel（本机已有 jar，不重复下载）
cp "../车万女仆/libs/bettermodel-3.4.1-paper.jar" "$PLUGINS/"
sha1sum "../车万女仆/libs/bettermodel-3.4.1-paper.jar" "$PLUGINS/craft-engine-paper-plugin-26.10-SNAPSHOT.jar"

# 2) 启动一次，让 BetterModel 生成配置与 models 目录（start.bat 带 pause，需在终端里跑）
#    cd "/e/我的世界插件/测试服" && ./start.bat
#    日志出现 "Done (" 后执行： /bettermodel reload   然后 stop

# 3) 确认目录存在且可写
ls -la "$PLUGINS/BetterModel/" "$PLUGINS/BetterModel/models/"
test -w "$PLUGINS/BetterModel/models" && echo "models/ 可写"

# 4) CE 基线（此时还没放我们的包，纯验证 CE 自身健康）
#    控制台： /ce reload all    → 期望无 ERROR、无状态冲突警告

# 5) 建工作区骨架（与 §1 目录树一致）
mkdir -p upstream build models tools docs \
         craftengine/create/configuration/{items,blocks,furniture} \
         craftengine/create/resourcepack/assets/create/{models/block,textures/block,textures/item,sounds} \
         plugin/src/main/{kotlin,resources}

# 6) 记录环境基线，供后续复现
cat > build/env.lock.json <<'EOF'
{"paper":"26.3-190","java":"26","craftengine":"26.10-SNAPSHOT","bettermodel":"3.4.1"}
EOF
```

### 1.5.2 已核实的环境事实（写进文档，避免后面反复猜）

| 组件 | 实测值 | 来源 |
| --- | --- | --- |
| Paper | `26.3` / `world_version=5023` / 资源包格式 `97.1` | `paper-26.3-190.jar` → `version.json` |
| CraftEngine | `26.10-SNAPSHOT`，`name: CraftEngine`，`api-version 1.20` | 其 `paper-plugin.yml` |
| BetterModel | `3.4.1`，`name: BetterModel`，`api-version 1.21.4` | 其 `paper-plugin.yml` |
| 两者形态 | **都是 Paper plugin**（`paper-plugin.yml`） | 同上 |
| TabooLib 插件依赖写法 | legacy `plugin.yml` + `depend: [CraftEngine, BetterModel]`，**该服已实跑** | `MuMaid-0.1.2.jar` → `plugin.yml` |

> 桥接插件照抄 MuMaid 的形态（TabooLib 生成 legacy `plugin.yml` + `depend`），
> 这是本服**已验证可用**的组合；不要改成 Paper plugin 形态，否则要重新验证类加载可见性。

### 1.5.3 验收标准

- [ ] `plugins/bettermodel-3.4.1-paper.jar` 已就位，`/bettermodel reload` 命令可用、日志无报错
- [ ] `plugins/BetterModel/models/` 存在且可写（后续 `cp` 的目标）
- [ ] `/ce reload all` 基线通过（无 ERROR）
- [ ] 工作区骨架与 §1 目录树逐项一致（`find . -type d` 可核对）
- [ ] `build/env.lock.json` 落盘

### 1.5.4 交接物

`build/env.lock.json` + 目录骨架 + 一段启动日志摘要（证明两个插件同时 ready）。

---

## 2. Agent 1 · 资源获取

**职责**：拿到 jar、校验完整性、解包、标出关键 `assets` 路径。**不做解析结论**。

### 2.1 可执行命令

```bash
mkdir -p upstream build

# 固定 CDN URL（Modrinth version id = UjX6dr61）
curl -fL --retry 3 --retry-delay 2 \
  -o upstream/create-1.21.1-6.0.10.jar \
  "https://cdn.modrinth.com/data/LNytGWDc/versions/UjX6dr61/create-1.21.1-6.0.10.jar"

# 完整性三重校验
stat -c '%s' upstream/create-1.21.1-6.0.10.jar            # 期望 19123767
sha1sum upstream/create-1.21.1-6.0.10.jar                  # 与 Modrinth 版本 JSON 的 files[].hashes.sha1 比对
unzip -t upstream/create-1.21.1-6.0.10.jar | tail -2       # 期望 No errors detected

# 取回许可证原文（私有自用声明必须与它同时存在）
curl -fL -o upstream/CREATE-LICENSE.md \
  "https://raw.githubusercontent.com/Creators-of-Create/Create/HEAD/LICENSE.md"

# 全量资源路径清单
unzip -Z1 upstream/create-1.21.1-6.0.10.jar | grep -E '^assets/' > build/create_files.txt
wc -l build/create_files.txt
```

> `sha1` 的期望值**执行时**从 `https://api.modrinth.com/v2/version/UjX6dr61` 的 `files[0].hashes.sha1` 现取，
> 写进 `upstream/upstream.lock.json`。计划不预填该哈希（避免凭记忆写错值）。

### 2.2 关键 `assets` 路径标注

| 路径 | 用途 | 本阶段是否导入 |
| --- | --- | --- |
| `assets/create/models/block/**` | 方块模型（含齿轮/家具的不规则几何） | ✅ 全部（挑选后） |
| `assets/create/models/item/**` | 物品模型（多为 `parent: create:block/x`） | ⚠️ 仅作**依赖关系参考**，不落盘 |
| `assets/create/blockstates/**` | 方块状态 → 模型映射 | ⚠️ 仅作参考（CE 自己管状态） |
| `assets/create/textures/block/**` | 方块/齿轮/家具贴图 | ✅（含 `.png.mcmeta`） |
| `assets/create/textures/item/**` | 2D 物品图标 | ✅（含 `.png.mcmeta`） |
| `assets/create/lang/{en_us,zh_cn}.json` | 名称/提示文案 | ✅ 只取名称键 |
| `assets/create/sounds.json` + `sounds/**` | 音效事件与 ogg | ⚠️ 本阶段仅登记，不导入 |
| `assets/create/flywheel/**` | Flywheel 渲染配置 | ❌ 不导入 |
| `data/create/**` | 配方/战利品/标签 | ❌ 不导入（越界） |

### 2.3 验收标准

- [ ] jar 体积 = `19123767` B，`sha1` 与 Modrinth 一致，`unzip -t` 无错误
- [ ] `build/create_files.txt` 行数 > 0 且包含 `assets/create/models/block/`
- [ ] `upstream/CREATE-LICENSE.md` 落盘，且其中含「All Rights Reserved」+ `src/main/resources/assets`
- [ ] `upstream/upstream.lock.json` 记录 url/size/sha1/时间，可据此复现

### 2.4 交接物

`upstream/create-1.21.1-6.0.10.jar`、`upstream/upstream.lock.json`、`build/create_files.txt`。

---

## 3. Agent 2 · 资源解析

**职责**：把 jar 变成**结构化清单 + 依赖图 + 可复用资源表**，并产出唯一的导入子集。
**不做**任何 YAML 与配置决策。

### 3.1 可执行命令

```bash
# 一次性解析，产物全部落 build/
python tools/extract_manifest.py \
  --jar upstream/create-1.21.1-6.0.10.jar \
  --out build/create_manifest.json \
  --report build/create_asset_report.md

# 依据清单挑子集（类别 + id 列表），生成依赖闭包
python tools/extract_manifest.py \
  --manifest build/create_manifest.json \
  --select build/selection.yml \
  --out build/create_subset.json

# 子集自检：每条 id 的 model→parent→texture 闭包必须完整
python tools/validate_pack.py --subset build/create_subset.json
```

`build/selection.yml`（人工挑选，**执行时按实测清单填写**，此处只示范结构）：

```yaml
# [待确认] 真实 id 以 build/create_asset_report.md 为准
categories:
  components: [cogwheel, large_cogwheel, shaft, gearbox]
  furniture:  [cuckoo_clock, toolbox]
```

### 3.2 解析规格（脚本必须产出什么）

| 输入 | 提取内容 |
| --- | --- |
| `blockstates/<id>.json` | `variants` / `multipart` 数量；引用的 model 路径集合 |
| `models/block/<id>.json` | `parent` 链、`textures` 键→路径、`elements` 数量、是否有 `rotation`、UV 范围 |
| `models/item/<id>.json` | `parent` 链终点（**判定「不规则物品」的关键**）、`display` 段 |
| `textures/**/*.png` | 宽高、`height / width` 推断帧数、对应 `.png.mcmeta` 是否存在 |
| `*.png.mcmeta` | `animation.frametime` / `frames` |
| `lang/en_us.json`、`zh_cn.json` | 只取 `block.create.*` / `item.create.*` 名称键 |
| `sounds.json` | 事件名 → ogg 路径（仅登记） |

### 3.3 分类判据（本阶段的分类核心）

| 类别 | 判据 | 说明 |
| --- | --- | --- |
| **齿轮等不规则物品** | `models/item/<id>.json` 的 `parent` 指向 `create:block/<id>`，或自身含 `elements` | 物品图标必须复用方块模型，**不能**用 `item/generated` |
| 常规 2D 物品 | `parent` 以 `item/generated` 结尾、`textures.layer0` 单张 | 走 CE `generation` 生成 |
| **家具类** | 需要展示实体 + 碰撞箱，不需要真实方块实体 | 走 CE `furniture`（CE-3 判据） |
| 完整立方体方块 | parent 链落在 `cube_all` / `cube_column` / `orientable` 且填满 0..16 | 可走 CE `blocks` + `auto_state` |
| 薄片 / 有轴向的部件 | 模型未填满 1×1×1（齿轮、轴、节流阀等） | **禁止** `auto_state: note_block`（CE-1） |

### 3.4 报告必须给出的四张表

1. **依赖闭包表**：`id → blockstate → model → parent 链 → texture 集合`（缺任一环即失败）
2. **共享贴图表**：被 ≥2 个模型引用的贴图（决定导入优先级，避免重复落盘）
3. **动画贴图表**：`PNG` 高 > 宽 或有 `.png.mcmeta` 的条目 + `frametime`（漏搬 mcmeta 就丢动画）
4. **可复用资源表**：可被我们新造方块直接复用的 parent 模型 / 通用贴图（如 casing 系列）

### 3.5 验收标准

- [ ] `build/create_asset_report.md` 含上述四张表，且每行可回溯到 jar 内真实路径
- [ ] `build/create_subset.json` 中每条 id 的闭包无缺失（`validate_pack.py` 退出码 0）
- [ ] 所有被选中的 PNG 均记录了尺寸；动画贴图 100% 标注了 `mcmeta`
- [ ] 报告里「预期清单」与 jar 实测不一致处，**以实测为准并显式注明差异**（禁止静默对齐）

### 3.6 交接物

`build/create_manifest.json`、`build/create_asset_report.md`、`build/create_subset.json`（→ A3 与 A4 的唯一输入）。

---

## 4. Agent 3 · CraftEngine 托管

**职责**：目录 / 命名空间 / 注册映射 / 配置片段。**只托管静态视觉资源**，动画交给 A4。

### 4.1 `pack.yml`

```yaml
author: linmumua
version: 0.1.0
description: Create（机械动力）资源托管 · 第 1 阶段实验包 · 资源来源 Create 6.0.10（All Rights Reserved，仅私有验证，不对外分发）
namespace: create
enable: true
```

### 4.2 三类托管方式（判定树）

```text
需要真实方块实体 / 逐块数据 / 方块光照？
├─ 是                      → blocks:  （且模型必须填满 1×1×1 → auto_state: note_block/mushroom_stem/solid）
└─ 否
   ├─ 需要像素级偏移 / 可坐 / 可点 → furniture: （展示实体 + interaction，不注册方块）
   └─ 仅作为图标或手持物        → items:     （不规则造型直接 path 到 block 模型）
```

| Create 类别 | CE 类型 | 理由 |
| --- | --- | --- |
| 齿轮/轴/齿轮箱（薄片、有轴向） | `items` +（可选）`furniture` 静态摆件 | 薄片**不能**占用完整方块组（CE-1）；朝向与旋转本阶段不做 |
| 家具（发条钟/工具箱等） | `furniture` + 承载 `items` | 无方块实体需求（CE-3） |
| casing 等完整立方体 | `blocks` + `auto_state` | 几何填满 1×1×1 |

### 4.3 配置片段

**A. 不规则物品（齿轮）——图标复用方块模型**

```yaml
items:
  create:cogwheel:
    material: paper
    data:
      item_name: '<!i><white><lang:item.create.cogwheel></white>'
    model:
      type: minecraft:model
      path: create:block/cogwheel      # 不规则造型来自方块模型
      # 不写 generation：写了会在 reload all 时按 parent+textures 重生成并覆盖美术产出
```

**B. 完整方块（casing 类）**

```yaml
blocks:
  create:andesite_casing:
    state:
      auto_state: note_block           # 模型必须填满 1×1×1，否则违反 CE-1
    settings:
      hardness: 2.0
      resistance: 6.0
      is_suffocating: true
      is_view_blocking: true
      can_occlude: true
      item: create:andesite_casing
      tags: ["minecraft:mineable/pickaxe"]
    loot: {template: default:loot_table/self}
```

**C. 家具（发条钟）——静态壳，动画在 A4 叠加**

```yaml
furniture:
  create:cuckoo_clock:
    settings:
      item: create:cuckoo_clock
      hit_times: 1
    variants:
      ground:
        loot_spawn_offset: 0,0.5,0
        elements:
          - type: item_display
            item: create:cuckoo_clock_model
            translation: 0,0.5,0      # 家具模型按底面 y=0 建模
            display_transform: none
            billboard: fixed
        hitboxes:
          - type: interaction
            position: 0,0,0           # x/z 箱体中心、y 箱体底面（相对方块中心）
            width: 0.9
            height: 1.2
            blocks_building: true
            interactive: true
    loot: {template: default:loot_table/furniture, arguments: {item: create:cuckoo_clock}}
```

承载物品：

```yaml
items:
  create:cuckoo_clock:
    material: paper
    data:
      item_name: '<!i><white><lang:item.create.cuckoo_clock></white>'
    model: {type: minecraft:model, path: create:item/cuckoo_clock}
    behavior:
      type: furniture_item
      furniture: create:cuckoo_clock
      rules: {ground: {rotation: four, alignment: center}}
```

### 4.4 映射表（结构示范，**真实 id 以 `create_subset.json` 为准**）

| Create id | 类别 | CE 类型 | 模型路径 | 承载/状态 | 动画（A4） |
| --- | --- | --- | --- | --- | --- |
| `cogwheel` | 不规则物品 | items | `create:block/cogwheel` | — | `spin`（loop） |
| `large_cogwheel` | 不规则物品 | items | `create:block/large_cogwheel` | — | `spin`（loop，反向） |
| `shaft` | 不规则物品 | items | `create:block/shaft` | — | `spin`（loop） |
| `cuckoo_clock` | 家具 | furniture + items | `create:item/cuckoo_clock` | interaction 0.9×1.2 | `tick` / `chime` |
| `andesite_casing` | 完整方块 | blocks | `create:block/andesite_casing` | `auto_state: note_block` | — |

> ⚠️ 上表 id 属**预期名**，A2 实测清单出来后必须逐条核对；不存在即删除，不做「差不多就行」的替换。

### 4.5 状态预算（新增方块前必须登记）

| 方块 ID | 形状 | 占用原版状态 | 备注 |
| --- | --- | --- | --- |
| `[待确认，随子集填写]` | 完整立方体 | `auto_state: note_block` | 每个方块独占 1 个状态 |

**铁律**：同一原版状态不得绑两个模型；薄片/半砖/栅栏类**禁止** `note_block`（CE-1），需要精确形状时写死 `state:`（CE-2）。

### 4.6 验收标准

- [ ] `/ce reload all` 无 YAML 解析错误、无状态冲突警告
- [ ] `/ce item get create:<id>` 对每个导入物品显示正确名称 + 正确模型（无紫黑块）
- [ ] `/ce debug furniture` 线框与模型包围盒吻合，无隐形墙、无下沉半格
- [ ] 每个 `model.path` 引用的文件**确实存在**于 `resourcepack/assets/create/`（`validate_pack.py` 检查存在性）
- [ ] 所有 `custom_model_data` / `item_model` 由 CE 派生，**无手写 JSON**落进 `assets/create/items/`

### 4.7 交接物

`craftengine/create/` 完整包 + `docs/02-CE托管映射.md`（含状态预算表与映射表终版）。

---

## 5. Agent 4 · BetterModel 动画

**职责**：识别需要动画的模型、产出 `.bbmodel`、设计 clip 与状态机、给验证方法。
**前置事实（已核实）**：BetterModel 只吃 `.bbmodel`，Create 是 Java 模组**没有 bbmodel**，必须自建或转换。

### 5.1 需要动画的对象（按「是否有可观察的运动」筛）

| 对象 | 运动 | 动画方案 | 本阶段必做 |
| --- | --- | --- | --- |
| 齿轮 / 大齿轮 / 轴 | 恒定绕轴旋转 | 单个 360° `spin` clip × `LOOP` | ✅ |
| 发条钟 | 指针步进 + 报时摆锤 | `tick`（loop）+ `chime`（once） | ✅ |
| 蒸汽机 / 机械压床 | 往复 | 往复 clip | ⏳ 子集确认后 |
| 静态家具（工具箱等） | 无 | 不需要 BetterModel | — |

### 5.2 可执行命令

```bash
# 1) 从 CE 已导入的方块模型生成 bbmodel（只转动画所需的最小几何）
python tools/java_model_to_bbmodel.py \
  --src craftengine/create/resourcepack/assets/create/models/block/cogwheel.json \
  --tex-dir craftengine/create/resourcepack/assets/create/textures/block \
  --name create_cogwheel \
  --out models/create_cogwheel.bbmodel

# 2) 结构自检（Cube 数、贴图引用、UV 越界、坐标范围）
python tools/java_model_to_bbmodel.py --lint models/create_cogwheel.bbmodel

# 3) 部署到测试服（BM 递归扫描该目录，模型 ID = 文件名小写）
cp models/*.bbmodel "/e/我的世界插件/测试服/plugins/BetterModel/models/"

# 4) 重载
#    服务端控制台： /bettermodel reload
```

### 5.3 转换规格（`java_model_to_bbmodel.py` 必须保证）

| 项 | 规则 |
| --- | --- |
| 坐标系 | Java 模型原点在方块**角**（0..16）；bbmodel 原点在**方块中心**（-8..8）→ 顶点统一 `p - 8` |
| 面 UV | Java `faces.{north,south,east,west,up,down}.uv` 是 4 元组或 `#tex` 变量；需展开成 bbmodel 的 `uv: [u1,v1,u2,v2]` |
| 贴图引用 | 从 `textures` 段取值，复制到 `models/` 旁的贴图目录，路径改为 bbmodel 相对引用 |
| 旋转 | `rotation.origin` 需同步 `-8`；`angle` 直接沿用（bbmodel 同为逆时针） |
| 骨骼 | 每件几何一个 bone，**命名稳定**（`cogwheel`、`needle_hour`），clip 靠 bone 名驱动 |
| 顶点范围 | 输出后校验 `x/z ∈ [-16,32]`、`y ∈ [0,32]`（越界客户端整块不渲染） |

### 5.4 动画 clip 与状态机

**clip 命名（写死，代码与模型两侧对齐）**

| clip | 时长 | 类型 | 用途 |
| --- | --- | --- | --- |
| `spin` | 2.0s（360°） | `LOOP` | 齿轮/轴恒转；速度由播放倍率控制 |
| `spin_slow` | 4.0s | `LOOP` | 低速档 |
| `tick` | 1.0s（秒针一跳） | `LOOP` | 发条钟走时 |
| `chime` | 2.5s | `PLAY_ONCE` | 报时摆锤 |

**状态机（本阶段只有 3 态，无玩法耦合）**

```text
        place / anchor register
IDLE ────────────────────────────▶ RUNNING (loop spin)
  ▲                                   │
  │        stop / chunk unload        │
  └───────────────────────────────────┘
RUNNING ──(播放倍率变更)──▶ RUNNING'  (同一 clip，换 AnimationModifier.speed)
```

| 事件 | 动作 |
| --- | --- |
| 锚点注册（放置/区块加载） | `modelOrNull(id)?.create(loc)` → 缓存 `DummyTracker` + `animate("spin", Loop(1.0))` |
| 拆除 / `ChunkUnloadEvent` | `tracker.close()` 并从缓存移除（**DummyTracker 无实体，不会自动清理**） |
| `/bettermodel reload` | 全部 tracker 失效且**不恢复** → 监听重载结果后按缓存位置**重建**（只缓存模型 ID 字符串与坐标，绝不缓存 tracker 引用） |
| 速度变更 | `animate("spin", AnimationModifier.speed(x))` 覆盖播放 |

### 5.5 最小桥接插件（仅动画验证，**不含玩法**）

> 没有调用方就没有动画。这是本阶段唯一的代码交付物，范围严格限定在「创建/销毁/倍率」。

```text
plugin/src/main/kotlin/com/linmumua/mucreate/
├─ MuCreatePlugin.kt        # enable/disable、注册监听
├─ model/AnimationAnchor.kt # 锚点数据（world, x, y, z, modelId, clip）
├─ model/TrackerRegistry.kt # UUID→DummyTracker 缓存；只存 id 字符串
├─ listener/AnchorListener.kt # ChunkUnload / 区块加载重建
└─ command/TestCommand.kt   # /mucreate test / stop / rate <x> / list
```

**构建与依赖来源（本机没有现成工程，照抄 MuMaid 的可用配置）**

`plugin/settings.gradle.kts`：

```kotlin
pluginManagement {
    repositories {
        gradlePluginPortal(); mavenCentral()
        maven("https://repo.tabooproject.org/repository/releases")
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://repo.tabooproject.org/repository/releases")
        maven("https://repo.momirealms.net/releases/")   // CraftEngine
    }
}
rootProject.name = "MuCreate"
```

`plugin/build.gradle.kts`（版本号全部取自 `车万女仆/build.gradle.kts`，同服已编译通过）：

```kotlin
plugins {
    kotlin("jvm") version "2.3.20"
    id("io.izzel.taboolib") version "2.0.38"
    id("com.gradleup.shadow") version "9.3.0"
}

taboolib {
    env { install(Basic, Bukkit, CommandHelper) }
    version { taboolib = "6.3.0-75b18a2"; coroutines = "1.7.3" }
    description {
        name("MuCreate"); load("STARTUP"); bukkitApi("26.1.2")
        dependencies { name("CraftEngine"); name("BetterModel") }
    }
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
kotlin { jvmToolchain(25) }

dependencies {
    compileOnly(kotlin("stdlib"))
    compileOnly("io.papermc.paper:paper-api:26.1.2.build.74-stable")
    compileOnly("net.momirealms:craft-engine-core:26.8.2") { isTransitive = false }
    compileOnly("net.momirealms:craft-engine-bukkit:26.8.2") { isTransitive = false }
    // BetterModel 没有可靠的公开 maven 坐标 → 直接引用本机在跑的 jar（与运行期版本一致）
    compileOnly(files("../车万女仆/libs/bettermodel-3.4.1-paper.jar"))
}
```

```bash
# Gradle：本机无独立 wrapper，直接借用已存在的 wrapper 版本（9.2.1）
cd plugin
cp -r ../../车万女仆/gradle ./gradle
cp ../../车万女仆/gradlew ../../车万女仆/gradlew.bat .
./gradlew clean shadowJar --no-daemon          # 产物 build/libs/MuCreate-0.1.0.jar
cp build/libs/MuCreate-0.1.0.jar "/e/我的世界插件/测试服/plugins/"
```

| 依赖 | 取法 | 依据 |
| --- | --- | --- |
| TabooLib 插件 `2.0.38` / `6.3.0-75b18a2` | `repo.tabooproject.org/repository/releases` | `车万女仆/build.gradle.kts` |
| `paper-api:26.1.2.build.74-stable` | `repo.papermc.io` | 同上 |
| `craft-engine-core/bukkit:26.8.2` | `repo.momirealms.net/releases` | 同上 |
| `bettermodel-3.4.1-paper.jar` | **本机文件引用**（无公开 maven） | 同上，maid 项目注释已说明 |
| Gradle wrapper | 复用 `车万女仆/gradle`（9.2.1） | `gradle-wrapper.properties` 实测 |

关键代码形态（API 已核实）：

```kotlin
val tracker = BetterModel.modelOrNull("create_cogwheel")
    ?.create(BukkitAdapter.adapt(location))          // DummyTracker，无载体实体
    ?: return logger.warning("模型缺失，跳过绑定")

tracker.animate(
    "spin",
    AnimationModifier.builder()
        .type(AnimationIterator.Type.LOOP)
        .speed(rate)
        .build()
) { /* onEnd：LOOP 不会触发，靠 rate 变更与 close 收尾 */ }
```

| 约束 | 原因 |
| --- | --- |
| 只缓存模型 ID 字符串 + 坐标 | `/bettermodel reload` 会关闭全部 tracker 且不恢复，缓存对象即永久失效 |
| 不 `setInvisible(true)` | 该端模型 display 会跟随实体隐身（女仆项目已踩），本方案干脆无载体 |
| `close()` 必须在 `disable` 与区块卸载时调用 | DummyTracker 无实体锚点，不关就泄漏 display 实体 |
| 命令只做验证 | 不做配方、不做动力、不做联动 |

### 5.6 验收标准

- [ ] `/bettermodel reload` 后 `models` 列表可见 `create_cogwheel` 等 ID（ID = 文件名小写）
- [ ] `/mucreate test` 在指定坐标生成锚点，客户端可见模型且**持续旋转**，无抖动、无紫黑
- [ ] `/mucreate rate 2` 转速加倍；`/mucreate stop` 模型立即消失
- [ ] 锚点所在区块卸载再加载后，模型**重新出现**且不重复（`/mucreate list` 计数不变）
- [ ] 服务器停止后重开无残留 display 实体（`/kill @e[type=item_display]` 前后对比）
- [ ] 模型包围盒与 CE 静态壳不互相穿模（把 BM 锚点关掉，CE 壳仍可见且位置一致）

### 5.7 交接物

`models/*.bbmodel` + `models/manifest.json`（模型 ID ↔ 源模型 ↔ clip 表）、`plugin/` 构建产物、`docs/03-动画与状态机.md`。

---

## 6. Agent 5 · 集成验证

### 6.1 加载顺序

| 顺序 | 组件 | 原因 |
| --- | --- | --- |
| 1 | Paper 26.3 | 宿主 |
| 2 | **CraftEngine** | 生成并推送资源包；物品/方块必须先就绪 |
| 3 | **BetterModel** | 扫描 `plugins/BetterModel/models/`，模型 ID 才可用 |
| 4 | 桥接插件 `MuCreate` | `depend: [CraftEngine, BetterModel]`，两者 ready 后才能拿 `modelOrNull` |

```yaml
# plugin.yml
name: MuCreate
version: 0.1.0
main: com.linmumua.mucreate.MuCreatePlugin
api-version: '1.21'
depend: [CraftEngine, BetterModel]
```

### 6.2 冲突检查清单

| 检查项 | 方法 | 通过判据 |
| --- | --- | --- |
| 原版状态占用 | `/ce reload all` 控制台 | 无 "state conflict" / 同状态双模型警告 |
| 命名空间 | `resourcepack/assets/create/` 与 CE `namespace` | 一致，无 `create:create:` 双前缀 |
| 物品模型来源 | `assets/create/items/*.json` | 只由 CE 生成，无手写残留 |
| 贴图动画 | 逐个动画贴图核对同名 `.png.mcmeta` | 帧集比例 = 帧数，客户端会动 |
| 模型坐标 | `validate_pack.py --models` | 顶点在 `[-16,32]×[0,32]×[-16,32]` |
| BM 与 CE 双渲染 | 关闭 BM 锚点看 CE 壳 | 无「同一物体画两遍」 |
| 实体泄漏 | `/mucreate list` vs `/kill @e[type=item_display]` | 数量对齐 |

### 6.3 验证清单（服务端 / 客户端分离）

**服务端**

```text
1. /ce reload all                      → 无 ERROR/WARN 冲突
2. /ce item get create:<每件>          → 名称+模型正确
3. /ce debug furniture                 → 线框与模型吻合
4. /mucreate test <x y z> <modelId>    → 返回成功与 tracker 计数
5. 卸载区块 → 重载区块                  → /mucreate list 计数回正，无重复
6. stop → start                        → 无残留 item_display
```

**客户端**

```text
1. 接受资源包（resource pack 格式 97.1）→ 无「不兼容」提示
2. 物品栏图标：齿轮为 3D 不规则形状（非紫黑方块）
3. 家具放置：朝向正确、贴地（不陷地/不悬空）、碰撞箱可感知
4. 动画：齿轮连续旋转、方向一致、无跳帧
5. F3+B 显示碰撞箱：与 /ce debug furniture 线框一致
```

### 6.4 常见问题处理

| 症状 | 首查 | 处置 |
| --- | --- | --- |
| 物品紫黑块 | 是否跑过 `/ce reload all` | 动过 PNG/模型必须 `reload all`，`reload config` 不够 |
| 家具不可见 | `elements[].item` 是否写**物品 ID** 而非模型路径 | 修正为承载物品 ID |
| 家具下沉半格 | `translation: 0,0.5,0` 是否漏写 | 家具模型按底面 y=0 建模 + 统一抬 0.5 |
| 动画贴图不动 | 同名 `.png.mcmeta` 是否落盘 | 字节原样搬运，不重写不格式化 |
| 模型整块不渲染 | 顶点是否越出 `[-16,32]` | 缩小模型 + CE 侧 `scale` 放大 |
| `modelOrNull` 返回 null | bbmodel 文件名 / 大小写 | 模型 ID = 文件名去扩展名**小写** |
| reload 后动画全停 | 是否缓存了 tracker 引用 | 只缓存 ID + 坐标，重载后重建 |
| 齿轮显示成方块 | `items.model.path` 指向 `item/generated` | 改为 `create:block/<id>` |

### 6.5 交接物

`docs/04-验收清单.md`（上述三份清单的勾选记录）+ 验证日志摘要。

---

## 7. 里程碑与交接链

| 里程碑 | 产出 | 阻塞条件 |
| --- | --- | --- |
| M1 资源落地 | jar + lock + 文件清单 | 无（可立即执行） |
| M2 清单与子集 | `create_manifest.json` / `_asset_report.md` / `_subset.json` | M1 |
| M3 CE 静态托管 | `craftengine/create/` 可 `reload all` | M2 + **子集确认** |
| M4 动画验证 | `models/*.bbmodel` + `/mucreate test` 旋转可见 | M3 + **桥接插件获准落测试服** |
| M5 集成收口 | 四份 docs + 验证记录 | M4 |

**交接链**：A1 → A2 → A3 →（A4 ∥ A3 的模型转换）→ A5。A3 与 A4 的接口是 `models/manifest.json` 里的「模型 ID ↔ CE 物品 ID」对照。

---

## 8. 风险与回退

| 风险 | 影响 | 回退 |
| --- | --- | --- |
| Create 资源 All Rights Reserved | 不可公开分发 | 已按私有自用执行；若要分发，切「clean-room 重绘」并重排 A2 交付物 |
| 资源包格式 97.1 与 1.21.1 资源代差距 | 整包不可用 | 已设计为逐资源导入 + CE 重生成，天然规避 |
| CE `26.10-SNAPSHOT` 非 release | 字段行为可能变动 | `[待确认]` 是否先升 release；YAML 只用 `docs/` 已验证字段 |
| Create 无 bbmodel | 动画必须自建 | 转换脚本 + 最小几何；失败则本阶段只交付 CE 静态托管 |
| DummyTracker 无实体锚点 | 区块卸载后泄漏 | `ChunkUnloadEvent` 强制 `close()` + `list` 计数校验 |
| 桥接插件需落生产服 | 污染现有测试服 | `[待确认]`；可先在本机另起临时端验证 |

---

## 9. 明确不做（范围守则）

1. 不做配方、战利品表、标签、进度（`data/create/**` 一律不导入）。
2. 不做动力/应力/齿轮传动换算等任何玩法运算。
3. 不做 Ponder 手册与引导。
4. 不做方块 6 向轴向的完整朝向逻辑（本阶段只验证静态壳 + 旋转动画）。
5. 不修改既有兄弟项目的任何文件（只读参考）。
6. 不把 Create 资源打进任何可分发的包、仓库或网盘。

---

## 10. 待你拍板的三件事

1. **CE 是否先升 release**（当前 `26.10-SNAPSHOT`）。
2. **桥接插件是否允许装进 `E:\我的世界插件\测试服`**（还是另起临时端）。
3. **A2 出清单后，哪些 id 进第 1 阶段子集**（我默认只取「齿轮/轴 + 2 件家具」跑通闭环）。

