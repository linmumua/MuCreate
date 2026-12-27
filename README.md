# MuCreate · Create 机械动力 Paper/Folia 服务端移植

MuCreate 是把 **Create（机械动力）** 模组的核心玩法移植到 **Paper / Folia 26.3** 服务端插件形态的实现：
齿轮传动、应力网络、机械臂、传送带、风车、加工机器、物流与调值界面等，全部以服务端插件 + 资源包（CraftEngine / 原版模型与着色器）的方式运行，无需客户端 Mod。

## 移植模组原地址

本项目的玩法、配方、模型与贴图均移植或参考自 **Create（机械动力）**：

- 官网：<https://createmod.com/>
- GitHub：<https://github.com/Creators-of-Create/Create>
- Modrinth：<https://modrinth.com/mod/create>
- CurseForge：<https://www.curseforge.com/minecraft/mc-mods/create>
- Create 6.0.10（1.21.1）源码基线：<https://github.com/Creators-of-Create/Create/tree/mc1.21.1/dev>

Create 采用 MIT License，版权归 Creators of Create 及其贡献者所有。本项目为独立的服务端移植实现，与原作者无关，也未获原作者官方认可。

## 运行依赖

| 依赖 | 说明 |
|---|---|
| Paper / Folia 26.3 | 服务端运行环境（Folia 区域线程安全） |
| [TabooLib](https://github.com/TabooLib/TabooLib) 6.3.0 | 插件框架（构建时自动拉取） |
| CraftEngine | 自定义方块 / 家具 / 物品 / 资源包托管（硬依赖） |
| ArcMenu | 调值界面与机械臂分配面板（硬依赖） |
| ProtocolLib 5.4.0+ | 虚拟展示实体（纯发包渲染，可选依赖） |

## 构建

需要 JDK 25，以及放置在本仓库之外的 ArcMenu 与 ProtocolLib jar（见 `plugin/build.gradle.kts` 的 `fileTree("../../../create/plugins")`，按你的目录结构调整该路径）。

```bash
cd plugin
./gradlew clean test jar taboolibMainTask
```

构建产物：`plugin/build/libs/MuCreate-0.1.0.jar`（已随仓库提交一份当前版本）。

## 当前进度

当前版本：**v0.1.0**，最近一次全量回归 **2127 项测试全部通过（0 失败、0 跳过）**。

### 已实现

- **传动与动力**：齿轮 / 大齿轮 / 传动杆 / 齿轮箱 / 十字齿轮箱 / 垂直十字箱 / 离合器 / 换挡器 / 可调链盒 / 手摇曲柄 / 创造马达 / 水车 / 风车轴承与帆 / 应力与过载拆除。
- **加工机器**：机械压机、石磨、粉碎轮、机械搅拌器 + 工作盆、鼓风机（推动 / 熔炼 / 水洗 / 烟熏 / 缠魂）、烈焰人燃烧室。
- **物流**：传送带（物品运输与玩家运动）、安山 / 黄铜漏斗、溜槽、置物台、机械臂（取放点、分配方法面板、固定占格）。
- **渲染与界面**：虚拟展示实体（ProtocolLib 纯发包，不占用服务端实体）、悬停护目镜面板、调值界面（ArcMenu / Dialog）、四角标记与 1px 预选框、客户端着色器测试齿轮。
- **资源托管**：CraftEngine 资源包自动释放、版本升级哈希判定、重复 ID 所有权仲裁、旧存档家具兼容层。

### 近期修复（第 19–22 轮）

- 粉碎轮支持回落研磨配方；石磨按原版转速计时。
- 安山漏斗每次取 1 个、黄铜最多 64 个；正常放置为吐出模式、潜行为吸入模式；溜槽下方堵塞时保留物品。
- 充能离合器本体随输入侧转动、下游停止；两侧独立动力源不再误判卡死。
- 鼓风机正反风按区间携带介质效果，切换介质后重新计时。
- 机械臂 Dialog 缺字修复、机械臂四角贴图（无文字）、1px 预选框链路补全。
- CraftEngine 兼容家具与 `generated.yml` 的 65 个重复 ID 自动去重（带安全白名单）。
- 新增可选的客户端着色器自转测试齿轮（`/mucreate shaderspin`，默认不覆盖核心 `item.vsh`）。

### 暂缓 / 未完成

- 液体系统：机械泵、储罐、软管、流体混合与蒸汽等（当前不做）。
- 转速控制器完整调速、可调链盒模拟信号、置物台合并规则、完整配方数据包。
- 未接入传动的机器（活塞、滑轮、轴承带结构、合成器等）。
- 实机画面与客户端发包量仍待真实服务器验收。

更详细的设计与验收记录见 `docs/` 与 `docs/plans/`。

## 目录结构

```
plugin/           插件源码（Kotlin，Gradle 工程）
  src/main/       Kotlin 源码与消息/配方资源
  src/test/       JUnit 回归测试（2127 项）
  build/libs/     构建产物 MuCreate-0.1.0.jar
craftengine/      CraftEngine 资源与配置（方块、家具、物品、模型、贴图、着色器）
docs/             设计与验收文档
docs/plans/       开发过程计划与交付记录
models/           Blockbench 模型工程文件
shaders/          自定义着色器源码
tools/            资源生成与检查脚本
arcmenu/          ArcMenu 界面资源
测试清单.md        功能测试清单
```

## 参考的开源项目

- [CAIMEOX/mc-shader](https://github.com/CAIMEOX/mc-shader)（Escher、ManifoldGarden）
- [YangMao-Minister/some_of_fx](https://github.com/YangMao-Minister/some_of_fx)
- [YangMao-Minister/BladeFlash](https://github.com/YangMao-Minister/BladeFlash)
- [Xiaoyu-2009/Xinyu-Attributes](https://github.com/Xiaoyu-2009/Xinyu-Attributes)

## 许可

本项目代码以 MIT License 发布；移植自 Create 的模型、贴图与配方版权归 Create 原作者所有，遵循 Create 的 MIT License。
