package com.linmumua.mucreate.gear

/**
 * 传动部件类型与传动参数的唯一来源。
 *
 * 改数值只改这里：碰撞尺寸在 CE 的 furniture YAML（`furniture/components.yml`），
 * 半径与基准转速在这里，两者语义不同不要混。
 *
 * 半径口径对齐 Create 原版：大齿轮直径是小齿轮的 2 倍。
 *
 * @author linmumua
 */
enum class GearType(
    /** CE 家具 ID 的后半段（`create:<id>`）。 */
    val id: String,
    /** 模型 ID（模型文件名去扩展名小写）。 */
    val modelId: String,
    /** 半径（小齿轮 = 1.0 基准）。 */
    val radius: Double,
    /** 独立放置时的基准转速（RPM）。 */
    val baseRpm: Double,
    /** 该类型作为动力源的应力容量（SU），非源为 0。 */
    val capacitySU: Double = 0.0,
    /**
     * 该类型作为负载的**应力系数**（SU / RPM），齿轮/轴为 0。
     *
     * 口径对齐 Create 的 `stressImpact`：实际需求 = 系数 × |RPM|（见 `GearNetwork.solveDetailed`）。
     */
    val demandSU: Double = 0.0,
    /** 轴端形态：决定沿哪些方向能与相邻件同轴对接（见 [ShaftEnds]）。 */
    val shaftEnds: ShaftEnds = ShaftEnds.LEGACY,
    /**
     * 单向件的固定背面朝向（单位向量）；null 表示按放置面决定。
     *
     * 只有 mixer（顶部接轴 → (0,1,0)）与 millstone（底部接轴 → (0,-1,0)）是固定的。
     */
    val fixedShaftDir: Triple<Int, Int, Int>? = null,
    /**
     * 作为动力源时，容量是否按转速缩放（Create 的发电机 `stressCapacity` 口径：SU/RPM × RPM）。
     * 手摇曲柄沿用旧口径（固定 256 SU），所以默认 false。
     */
    val capacityPerRpm: Boolean = false,
    /** 是否只有轮缘挨着水时才出力（水车）。 */
    val needsWater: Boolean = false,
    /**
     * 轴恒为水平、外壳只做地面放置并随玩家朝向转（CE 侧 "h" 姿态）。
     * 放置时轴取玩家朝向的水平轴，不看点击面（见 [horizontalClipFor]）。
     */
    val horizontalByFacing: Boolean = false,
    /**
     * 单向件只能放地面、正面朝玩家：背面（接轴端）取玩家水平朝向，不看点击面（见 [facingBackClipFor]）。
     */
    val backByFacing: Boolean = false,
) {

    // 注意：枚举常量不能引用 companion 里的 const（初始化顺序问题），所以这里写字面量。
    // 数值的唯一来源仍是 companion 中的常量，下面用 init 块断言两者一致。
    SMALL("cogwheel", "create_cogwheel", 1.0, 32.0),
    LARGE("large_cogwheel", "create_large_cogwheel", 2.0, 16.0),
    /** 传动杆不做啮合换算，只传递同轴转速。 */
    SHAFT("shaft", "create_shaft", 1.0, 32.0),
    /**
     * 齿轮箱：视为小齿轮尺寸的**换向节点**（不是齿圈，见 [meshes] 与 [cog]）。
     *
     * ## 竖十字形态不是另一种方块
     *
     * Create 里 `create:vertical_gearbox` **只是物品**：`VerticalGearboxItem extends BlockItem`
     * 且构造时传的就是 `AllBlocks.GEARBOX`（已核
     * `.tmp_decomp/gearbox/cls/.../gearbox/VerticalGearboxItem.class` 构造器字节码）。
     * 放置后它是**同一个 `gearbox` 方块**，只是 `AXIS` 属性被改写成 X 或 Z，
     * 于是 4 根半轴落在 `±Y` 与另一个水平轴上（见 [GearDirection.gearboxPorts]）。
     *
     * 所以这里**不新增枚举常量**：竖型就是 `GEARBOX` + `axis ∈ {X, Z}`，
     * 传动口径完全一致，只有"物品身份"不同（[gearboxItemIdFor]）。
     * 新增一个 `VERTICAL_GEARBOX` 常量会造出第二个 CE 家具 id 与第二套模型，
     * 与"同一 gearbox 方块的 X/Z 轴形态"直接矛盾。
     */
    GEARBOX("gearbox", "create_gearbox", 1.0, 32.0),

    /**
     * 手摇曲柄：整套传动网的**第一个动力源**（玩家右键手摇输入转速）。
     *
     * 尺寸取小齿轮口径（radius = 1.0、baseRpm = 32.0）：
     * 曲柄摇一圈所带动的转速与小齿轮的基准转速一致，同尺寸也让
     * 「曲柄 + 小齿轮」能在同一层高度上并排（见 [PlacementRules]）。
     *
     * **不参与啮合**（[meshes] = false），与传动杆同口径，理由三条：
     * 1. 机械上没有盘面：Create 的 `HandCrankBlock` 只有一条沿自转轴伸出的轴
     *    （`hasShaftTowards` 只对背面为真），没有齿轮的齿圈，谈不上"咬合"；
     * 2. 曲柄是**输入**而非传动中间件：它的转速由玩家手摇决定，
     *    不存在"上游按半径比把它带动到多少转"的语义。若让它参与啮合，
     *    相邻齿轮会反过来按半径比改写手摇输入的转速 —— 那是虚构的物理；
     * 3. 传动的唯一正确形态是"轴对轴"：曲柄只做同轴 `+1` 传递
     *    （[GearKinematics.ratio] 规则 1），与任何齿轮、齿轮箱都不建立啮合边。
     *
     * 注意 [isSource]：求解器会把连通分量里的曲柄**优先当作源**
     * （见 `GearNetwork.sourceOf`），所以它不是"能被动转起来的部件"。
     *
     * 应力方面它是唯一有容量的部件：容量 256 SU（参考 Create 手摇源配置），
     * 即整张手摇传动网最多带动 256 SU 的负载。
     */
    CRANK("hand_crank", "create_hand_crank", 1.0, 32.0, capacitySU = 256.0),

    // ------------------------------------------------------------------ 第 1 批动力部件
    // 数值按 Create 6.0 默认配置（CStress / CKinetics）。非源部件 baseRpm 取 0：
    // 它们自己不产生转速，只有被源带动时才转（无源分量整段为 0，见 GearNetwork）。

    /** 链式传动箱：贯通 + 垂直平面内与相邻链盒 +1 联动。 */
    ENCASED_CHAIN_DRIVE("encased_chain_drive", "create_encased_chain_drive", 1.0, 0.0, shaftEnds = ShaftEnds.THROUGH),

    /** 可调链式变速箱：同链盒；红石充能时向外 ratio = 2（见 GearKinematics 规则 6）。 */
    ADJUSTABLE_CHAIN_GEARSHIFT("adjustable_chain_gearshift", "create_adjustable_chain_gearshift", 1.0, 0.0, shaftEnds = ShaftEnds.THROUGH),

    /** 离合器：红石充能时两端断开。 */
    CLUTCH("clutch", "create_clutch", 1.0, 0.0, shaftEnds = ShaftEnds.THROUGH),

    /** 换挡器：红石充能时输出端反向。 */
    GEARSHIFT("gearshift", "create_gearshift", 1.0, 0.0, shaftEnds = ShaftEnds.THROUGH),

    /** 飞轮：Create 6 起是纯装饰贯通件，不产生也不消耗应力。 */
    FLYWHEEL("flywheel", "create_flywheel", 1.0, 0.0, shaftEnds = ShaftEnds.THROUGH),

    /** 粉碎轮：8 SU/RPM。 */
    CRUSHING_WHEEL("crushing_wheel", "create_crushing_wheel", 1.0, 0.0, demandSU = 8.0, shaftEnds = ShaftEnds.THROUGH),

    /** 动力辊压机：8 SU/RPM。 */
    MECHANICAL_PRESS(
        "mechanical_press", "create_mechanical_press", 1.0, 0.0,
        demandSU = 8.0, shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true,
    ),

    /**
     * 水车：8 RPM、32 SU/RPM（总 256 SU）。只有轮缘挨着水时才出力。
     * 出力**方向**由水流决定（见 [KineticEnvironment.flowScore] 与 [GearNetwork.Node.waterFlowSign]）：
     * 水从轮盘哪一侧推动、推向哪个切向，就决定正/反转；两侧反向抵消、同向叠加，无水停转。
     */
    WATER_WHEEL(
        "water_wheel", "create_water_wheel", 1.0, 8.0,
        capacitySU = 32.0, shaftEnds = ShaftEnds.THROUGH, capacityPerRpm = true, needsWater = true,
    ),

    /** 大型水车：4 RPM、128 SU/RPM（总 512 SU）。出力方向同样随水流方向决定（轮盘平面两侧判定）。 */
    LARGE_WATER_WHEEL(
        "large_water_wheel", "create_large_water_wheel", 1.0, 4.0,
        capacitySU = 128.0, shaftEnds = ShaftEnds.THROUGH, capacityPerRpm = true, needsWater = true,
    ),

    /**
     * 创造马达：默认 16 RPM，容量 16384 SU/RPM（Create `CStress` 默认值，16 RPM 时 262144 SU）。
     *
     * 转速来自 `ValueBoxStore`（可正可负 = 正/反转），由求解器折算成 `Speed.reversed`。
     *
     * **出轴**：原版 `CreativeMotorBlock.hasShaftTowards(face) = face == FACING` 只有 FACING 一端有轴；
     * 本插件按用户实测要求改为**两端都能输出**（模型 `create:block/creative_motor_spin` 的轴本就贯穿
     * 0..16 整块、两端可见）。见 [GearKinematics.hasShaftTowards]。这是对原版的**有意偏离**。
     */
    CREATIVE_MOTOR(
        "creative_motor", "create_creative_motor", 1.0, 16.0,
        capacitySU = 16384.0, shaftEnds = ShaftEnds.BACK, capacityPerRpm = true,
    ),

    /** 鼓风机：2 SU/RPM，背面接轴。 */
    ENCASED_FAN("encased_fan", "create_encased_fan", 1.0, 0.0, demandSU = 2.0, shaftEnds = ShaftEnds.BACK),

    /** 动力钻头：4 SU/RPM，背面接轴。 */
    MECHANICAL_DRILL("mechanical_drill", "create_mechanical_drill", 1.0, 0.0, demandSU = 4.0, shaftEnds = ShaftEnds.BACK),

    /** 动力锯：4 SU/RPM，背面接轴。 */
    MECHANICAL_SAW("mechanical_saw", "create_mechanical_saw", 1.0, 0.0, demandSU = 4.0, shaftEnds = ShaftEnds.BACK),

    /** 动力搅拌器：4 SU/RPM，轴固定为 Y、从顶部接轴。 */
    MECHANICAL_MIXER(
        "mechanical_mixer", "create_mechanical_mixer", 1.0, 0.0,
        demandSU = 4.0, shaftEnds = ShaftEnds.BACK, fixedShaftDir = Triple(0, 1, 0),
    ),

    /** 石磨：4 SU/RPM，轴固定为 Y、从底部接轴。 */
    MILLSTONE(
        "millstone", "create_millstone", 1.0, 0.0,
        demandSU = 4.0, shaftEnds = ShaftEnds.BACK, fixedShaftDir = Triple(0, -1, 0),
    ),

    // ------------------------------------------------------------------ 第 2 批动力部件
    // 本批只做传动：活塞伸缩、轴承带动结构体、绳索收放、指针、程序序列、调速均不实现（第 3 批）。
    // 负载系数按 Create 6.0 默认 CStress（stressImpact）。

    /** 程序齿轮箱：本批不做序列，当作 ratio 1 的贯通件。 */
    SEQUENCED_GEARSHIFT("sequenced_gearshift", "create_sequenced_gearshift", 1.0, 0.0, shaftEnds = ShaftEnds.THROUGH),

    /**
     * 转速控制器：本批不做调速，当作 ratio 1 的贯通件。
     * Create 里它的输入轴恒为水平，并通过顶部啮合输出；本批只保留贯通，轴随玩家朝向取水平。
     */
    ROTATION_SPEED_CONTROLLER(
        "rotation_speed_controller", "create_rotation_speed_controller", 1.0, 0.0,
        shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true,
    ),

    /** 速度表：贯通，负载 0（指针第 3 批）。 */
    SPEEDOMETER("speedometer", "create_speedometer", 1.0, 0.0, shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true),

    /** 应力表：贯通，负载 0（指针第 3 批）。 */
    STRESSOMETER("stressometer", "create_stressometer", 1.0, 0.0, shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true),

    /** 起重机轴：贯通，负载 0（红石切换与起重机架第 3 批）。 */
    GANTRY_SHAFT("gantry_shaft", "create_gantry_shaft", 1.0, 0.0, shaftEnds = ShaftEnds.THROUGH),

    /** 钢梁包轴：贯通，负载 0。Create 里只有水平轴（钢梁是水平的），轴随玩家朝向取水平。 */
    METAL_GIRDER_ENCASED_SHAFT(
        "metal_girder_encased_shaft", "create_metal_girder_encased_shaft", 1.0, 0.0,
        shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true,
    ),

    /**
     * 动力泵：4 SU/RPM，贯通。
     * Create 里泵同时是 `ICogWheel`（能与小齿轮啮合）；本批只做同轴贯通，不做啮合，待后续批次。
     */
    MECHANICAL_PUMP("mechanical_pump", "create_mechanical_pump", 1.0, 0.0, demandSU = 4.0, shaftEnds = ShaftEnds.THROUGH),

    /**
     * 动力活塞：4 SU/RPM，贯通（伸缩第 3 批）。
     * 外壳只做地面放置、随玩家朝向转（与 CE 侧对齐），轴取玩家朝向的水平轴。
     * Create 原版活塞是 6 向朝向，本批不做竖放。
     */
    MECHANICAL_PISTON(
        "mechanical_piston", "create_mechanical_piston", 1.0, 0.0,
        demandSU = 4.0, shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true,
    ),

    /** 粘性动力活塞：同动力活塞。 */
    STICKY_MECHANICAL_PISTON(
        "sticky_mechanical_piston", "create_sticky_mechanical_piston", 1.0, 0.0,
        demandSU = 4.0, shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true,
    ),

    /** 绳索滑轮：4 SU/RPM，贯通；Create 里轴恒为水平，轴随玩家朝向取水平。 */
    ROPE_PULLEY(
        "rope_pulley", "create_rope_pulley", 1.0, 0.0,
        demandSU = 4.0, shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true,
    ),

    /** 软管滑轮：同绳索滑轮。 */
    HOSE_PULLEY(
        "hose_pulley", "create_hose_pulley", 1.0, 0.0,
        demandSU = 4.0, shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true,
    ),

    /** 电梯滑轮：同绳索滑轮。 */
    ELEVATOR_PULLEY(
        "elevator_pulley", "create_elevator_pulley", 1.0, 0.0,
        demandSU = 4.0, shaftEnds = ShaftEnds.THROUGH, horizontalByFacing = true,
    ),

    /** 转盘：4 SU/RPM，单向，从底部接轴（背面固定 -Y）。 */
    TURNTABLE(
        "turntable", "create_turntable", 1.0, 0.0,
        demandSU = 4.0, shaftEnds = ShaftEnds.BACK, fixedShaftDir = Triple(0, -1, 0),
    ),

    /** 动力轴承：4 SU/RPM，单向，背面随点击面（带动结构体第 3 批）。 */
    MECHANICAL_BEARING("mechanical_bearing", "create_mechanical_bearing", 1.0, 0.0, demandSU = 4.0, shaftEnds = ShaftEnds.BACK),

    /** 发条轴承：同动力轴承。 */
    CLOCKWORK_BEARING("clockwork_bearing", "create_clockwork_bearing", 1.0, 0.0, demandSU = 4.0, shaftEnds = ShaftEnds.BACK),

    /**
     * 风车轴承：由**帆**驱动的动力源（Create 里它是 `MechanicalBearingBlockEntity`
     * 的子类，只额外做两件事：`isWindmill() = true`、用帆数改写 `getGeneratedSpeed()`）。
     *
     * ## 转速
     *
     * `clamp(sails / 8, 1, 16)` RPM，见 [com.linmumua.mucreate.windmill.WindmillSpeed]。
     * 本枚举的 [baseRpm] 保持 `0.0`：帆数不在类型里，而在**结构**里，
     * 所以真实转速走 `GearNetwork.solveDetailed` 的 `sourceRpm` 回调覆盖
     * （与创造马达读 `ValueBoxStore` 同一套机制）。留 0 是安全的兜底 ——
     * 帆数未知时它不会凭空出力。
     *
     * ## 应力
     *
     * 容量 **512 SU/RPM**（`capacityPerRpm = true`，即实际容量 = 512 × |RPM|），
     * 已核 Create 6.0.10 字节码：`AllBlocks` 里 `windmill_bearing` 的
     * `CStress.setCapacity` 常量为 `512.0d`（与水车 32、大水车 128 同一张表）。
     * 16 RPM 时即 8192 SU —— 风车的定位是"慢而力大"。
     *
     * ## 注意：它**不是**负载
     *
     * [demandSU] 恒为 0：风车轴承自己是发电机，不消耗应力。
     * 这一条很重要 —— 见 `GearNetwork.solveDetailed` 的应力汇总：
     * 非源的节点会被算成负载，所以只要 `isActiveSource` 为假（帆数未知 / 不够 8 片），
     * 它就会落到负载分支，此时 0 系数意味着**贡献恰好为 0**，
     * 与加入风车之前的行为逐位一致。这就是为什么"未收集到帆数前不出力"是安全的默认值。
     */
    WINDMILL_BEARING(
        "windmill_bearing", "create_windmill_bearing", 1.0, 0.0,
        capacitySU = 512.0, shaftEnds = ShaftEnds.BACK, capacityPerRpm = true,
    ),

    /** 机械手：4 SU/RPM，单向，背面随点击面。 */
    DEPLOYER("deployer", "create_deployer", 1.0, 0.0, demandSU = 4.0, shaftEnds = ShaftEnds.BACK),

    /**
     * 动力合成器：2 SU/RPM，单向。只能放地面，正面朝玩家（家具 yaw = 玩家 yaw + 180，与 CE 外壳一致），
     * 所以接轴端（背面）= 玩家朝向那一侧，见 [facingBackClipFor]。
     * Create 里相邻合成器之间还会互相传动，本批不做。
     */
    MECHANICAL_CRAFTER(
        "mechanical_crafter", "create_mechanical_crafter", 1.0, 0.0,
        demandSU = 2.0, shaftEnds = ShaftEnds.BACK, backByFacing = true,
    ),

    /** 弹射置物台：2 SU/RPM，单向，从底部接轴（背面固定 -Y）。 */
    WEIGHTED_EJECTOR(
        "weighted_ejector", "create_weighted_ejector", 1.0, 0.0,
        demandSU = 2.0, shaftEnds = ShaftEnds.BACK, fixedShaftDir = Triple(0, -1, 0),
    ),

    /**
     * 动力压路机（Create `create:mechanical_roller`）。
     *
     * **本枚举只为“能被传动网认出来、能被放置链路接管”而加**，压路行为（铺路 / 压平）
     * 不在本次范围内：`baseRpm = 0.0` 表示它不是动力源，只有被源带动时才转
     * （无源分量整段为 0，见 [GearNetwork]）。
     *
     * 轴端口径对齐 Create 的 `RollerBlock`：它是
     * `HorizontalDirectionalBlock` 的直接子类（`extends AttachedActorBlock`），
     * 放置时 `FACING = ctx.getHorizontalDirection().getOpposite()` ——
     * 正面朝向玩家、背后接轴，所以这里用 [backByFacing]：
     * 轴恒为水平、4 向朝向、接轴端取玩家水平朝向（与 [MECHANICAL_CRAFTER] 同口径）。
     * 详见 [GearType.facingBackClipFor]。
     *
     * 应力系数暂为 0（本批不做应力与压路行为），不是漏填：
     * Create 的 `IRotate.StressImpact` 取值要按 `CStress` 的 roller 条目核对后再补，
     * 未核对就写一个数会直接把整张网的应力算错。
     *
     * 模型与资源包白名单由另一条线负责（本批只到枚举与绑定）：
     * 还需要 CE furniture 配置（`create:mechanical_roller` 的碰撞箱 / 4 向 rotation）、
     * 模型 `create_mechanical_roller` 及其 4 个朝向 clip。
     */
    MECHANICAL_ROLLER(
        "mechanical_roller", "create_mechanical_roller", 1.0, 0.0,
        shaftEnds = ShaftEnds.BACK, backByFacing = true,
    ),
    ;

    /**
     * 轴端形态。
     *
     * - [LEGACY]：本批之前的齿轮 / 传动杆 / 齿轮箱 / 曲柄，沿用 [GearKinematics.ratio] 的原规则；
     * - [THROUGH]：贯通型，两端都是轴，沿自转轴两侧都能对接，不与齿轮啮合；
     * - [BACK]：单向型，只有背面一端是轴（Create 的 `DirectionalKineticBlock` 背面输入口径）。
     */
    enum class ShaftEnds { LEGACY, THROUGH, BACK }

    /**
     * 齿轮啮合角色：决定 [GearKinematics.ratio] 是否把该部件当成"有齿圈的齿轮"来建立啮合边。
     *
     * 逐条对齐 Create 的 `ICogWheel.isSmallCog` / `isLargeCog`（`isSmallCog` 默认 = `!isLargeCog`）：
     * - [SMALL] / [LARGE]：有齿圈的小 / 大齿轮（含**内部装了一颗小齿轮**、`implements ICogWheel`
     *   的工作方块）。只有这些才会与相邻齿轮建立 `-1` / `-2` / `-0.5` 的齿面啮合边。
     * - [NONE]：没有齿圈 —— 传动杆、手摇曲柄、齿轮箱（`GearboxBlock` 不是 `ICogWheel`），
     *   以及只带轴的加工机器（压机 / 锯 / 鼓风机 / 钻头 / 粉碎轮 / 转盘 / 机械手 / 弹射置物台 / 轴承…）。
     *   它们只能从轴端接入（同轴 `+1`），不能与齿轮侧向啮合。
     */
    enum class CogClass { NONE, SMALL, LARGE }

    /**
     * 是否「参与啮合」的齿轮类（有盘面、能和别人咬合）。
     *
     * 小齿轮、大齿轮为 true；传动杆与手摇曲柄只有轴，只做同轴传递（false）。
     *
     * **齿轮箱也归在 true**：它按半径 1.0（与小齿轮同尺寸，便于放置助手与应力口径），
     * 但它的**连边**并不走齿面啮合（[GearKinematics.ratio] 规则 2~4）——Create 的
     * `GearboxBlock` 不是 `ICogWheel`，靠锥齿轮换向、不做齿面滚动约束。齿轮箱的连边
     * 由 `ratio` 的「规则 0.5」按 4 面垂直对接单独处理（沿自转轴方向没有轴、只连垂直面）。
     */
    val meshes: Boolean get() = this == SMALL || this == LARGE || this == GEARBOX

    /**
     * 是否为齿轮箱类型。
     *
     * 普通齿轮箱与竖十字齿轮箱**共用一个类型**（竖型只是同一个方块的 AXIS = X/Z 摆放，
     * 见 [GEARBOX]），所以这里只有一个常量参与判定。
     */
    val isGearbox: Boolean get() = this == GEARBOX

    /**
     * 齿面啮合角色（[CogClass]），对齐 Create `ICogWheel.isSmallCog / isLargeCog`（已核 6.0.10 字节码）。
     *
     * 只有真正带**齿圈**的部件才参与齿面啮合。工作方块里，原版 `implements ICogWheel` 的只有四台：
     * - 动力搅拌器 [MECHANICAL_MIXER]（`getRotationAxis = Y`、`hasShaftTowards = false`，只能靠啮合）
     * - 石磨 [MILLSTONE]（轴 Y、底部可接轴，另有齿圈）
     * - 动力合成器 [MECHANICAL_CRAFTER]（轴 = 水平朝向轴、`hasShaftTowards = false`）
     * - 动力泵 [MECHANICAL_PUMP]（轴 = 朝向轴、`hasShaftTowards = false`）
     *
     * 这四台都没有覆写 `isLargeCog()`，走接口默认实现 `isLargeCog = false` ⇒ `isSmallCog = true`，
     * 即"内部装了一颗小齿轮"：可被**相邻小齿轮（同轴向、正交侧面）以 `-1`**、
     * **相邻大齿轮（同轴向、斜位相邻）以 `-2` / `-0.5`** 啮合。
     *
     * 其余工作方块（压机 / 锯 / 鼓风机 / 钻头 / 粉碎轮 / 转盘 / 机械手 / 弹射置物台 / 轴承等）
     * 都**不是** `ICogWheel`，[cog] = [CogClass.NONE]，只能从轴端接入。
     *
     * 口径与 [meshes] 的区别：[meshes] 是旧齿轮概念（仅 SMALL / LARGE / GEARBOX），
     * 决定旧版 [GearKinematics.ratio] 的"是否有盘面"闸门；[cog] 是"能否齿面啮合"的单一来源，
     * 同时覆盖内部带小齿轮的工作方块。二者刻意分开，避免影响旧网格。
     */
    val cog: CogClass get() = when (this) {
        SMALL -> CogClass.SMALL
        LARGE -> CogClass.LARGE
        MECHANICAL_MIXER, MILLSTONE, MECHANICAL_CRAFTER, MECHANICAL_PUMP -> CogClass.SMALL
        else -> CogClass.NONE
    }

    /** 是否为"内部带小齿轮"的部件（[CogClass.SMALL]）。 */
    val isSmallCog: Boolean get() = cog == CogClass.SMALL

    /** 是否为第 1 批新增的动力部件（走 [GearKinematics.ratio] 的 Part 重载新规则）。 */
    val isBatchPart: Boolean get() = shaftEnds != ShaftEnds.LEGACY

    /**
     * 该类型的模型是否提供**啮合相位 clip 变体**（`_p225` / `_p1125`，见 [clipVariant]）。
     *
     * 只有真正参与啮合的齿轮类需要：小齿轮（8 齿）与大齿轮（16 齿）的半齿错位不同，
     * 同一副模型不能同时表达三种错位，只好在模型里各存一份、按 `RotationDrive.meshPhase`
     * 的返回值挑一份播放（相位口径见那里的 KDoc）。
     *
     * 为什么齿轮箱不算：Create 里 `GearboxBlock` 不是 `ICogWheel`（它靠锥齿轮换向，
     * 不参与齿面滚动约束），`RotationDrive.meshPhase` 对它也恒返回 0；
     * 若这里把它算进来，就会去找一个根本不存在的 `spin_p225`，`animate` 静默失败、齿轮箱不转。
     *
     * encased 变体（`andesite_encased_cogwheel` 等）经 [byModelId] 已经归一成 [SMALL] / [LARGE]，
     * 所以这条判定对它们同样成立，不需要另列别名。
     */
    val needsPhaseVariants: Boolean get() = this == SMALL || this == LARGE

    /**
     * 是否为链盒（参与垂直平面内的链传动）。
     */
    val isChainBox: Boolean get() = this == ENCASED_CHAIN_DRIVE || this == ADJUSTABLE_CHAIN_GEARSHIFT

    /** 是否受红石控制（充能状态需要采样）。 */
    val isRedstoneControlled: Boolean get() = this == CLUTCH || this == GEARSHIFT || this == ADJUSTABLE_CHAIN_GEARSHIFT

    /**
     * 是否为**动力源**类型。
     *
     * 手摇曲柄、创造马达、水车、风车轴承。
     * 水车与风车是否真的出力还要看 [GearNetwork.Node.active]
     * （水车无水 / 风车帆数未知或不足 8 片时当作不出力的普通件）。
     */
    val isSource: Boolean get() = this == CRANK || this == CREATIVE_MOTOR ||
        this == WATER_WHEEL || this == LARGE_WATER_WHEEL || this == WINDMILL_BEARING

    companion object {
        /** 小齿轮半径（基准单位）。 */
        const val RADIUS_SMALL = 1.0

        /** 大齿轮半径 = 2 × 小齿轮。 */
        const val RADIUS_LARGE = 2.0

        /** 小齿轮基准转速（RPM）。 */
        const val BASE_RPM = 32.0

        /** 大齿轮基准转速 = BASE_RPM / 2。 */
        const val LARGE_BASE_RPM = BASE_RPM / 2.0

        /** 外啮合必然反转方向。 */
        const val DIRECTION_FLIP_ON_MESH = true

        /** 按 CE 物品 id 反查；不认识返回 null。兼容 encased 变体。 */
        fun byId(id: String): GearType? =
            entries.firstOrNull { it.id == id } ?: ALIASES[id]

        /**
         * 物品 / 方块 id → 基础类型的别名表。
         *
         * 这些 id 在 Create 里是「齿轮/传动杆装进机壳」的方块，传动半径与基础件一致，
         * 只是外形多了一层外壳，所以传动逻辑按基础类型算，但**模型要用各自的**。
         * 资源侧已为它们生成 `create_<id>` 及 `_x`/`_z` 变体。
         *
         * `vertical_gearbox` 是**物品别名**而不是独立方块：`VerticalGearboxItem` 构造时传的是
         * `AllBlocks.GEARBOX`（已核字节码），放置后就是同一个 `gearbox` 方块、只是 AXIS 为 X/Z。
         * 放进同一张表是因为 `byId` 的调用方（放置、预览、引导、诊断）拿到的都可能是物品 id，
         * 而它们需要的传动口径与 `GEARBOX` 完全一致。
         */
        private val ALIASES: Map<String, GearType> = mapOf(
            "andesite_encased_cogwheel" to SMALL,
            "brass_encased_cogwheel" to SMALL,
            "andesite_encased_large_cogwheel" to LARGE,
            "brass_encased_large_cogwheel" to LARGE,
            "andesite_encased_shaft" to SHAFT,
            "brass_encased_shaft" to SHAFT,
            "vertical_gearbox" to GEARBOX,
        )

        /** 该 CE id 对应的基础模型名（`create_<id>`），用于拼朝向后缀。 */
        fun baseModelIdOf(ceId: String): String = "create_$ceId"

        /** 按 模型 id 反查；兼容 `_x` / `_z` 朝向后缀与 encased 变体。 */
        fun byModelId(modelId: String): GearType? {
            val base = modelId.removeSuffix("_x").removeSuffix("_z")
            entries.firstOrNull { it.modelId == base }?.let { return it }
            // create_andesite_encased_cogwheel -> andesite_encased_cogwheel
            val ceId = base.removePrefix("create_")
            return ALIASES[ceId]
        }

        /** 尺寸是否相同（用于摆放限制：正交相邻必须同尺寸）。 */
        fun sameSize(a: GearType, b: GearType): Boolean = a.radius == b.radius

        // ------------------------------------------------------------ 齿轮箱：竖十字形态

        /**
         * 齿轮箱的**两个**物品 id。
         *
         * 原版里它们是同一个方块的两个物品：`gearbox` 与 `vertical_gearbox`
         * （`VerticalGearboxItem` 构造时传 `AllBlocks.GEARBOX`，已核字节码）。
         * 所以"是不是齿轮箱物品"不能用 `GearType.byId(...) == GEARBOX` 之外的隐式判断，
         * 这里给出唯一来源，供放置 / 掉落 / 配方引用共用。
         */
        val GEARBOX_ITEM_IDS: Set<String> = linkedSetOf("gearbox", "vertical_gearbox")

        /**
         * 已放置齿轮箱按自转轴决定**掉落哪个物品**。
         *
         * 逐字对齐 `GearboxBlock.getDrops` / `getCloneItemStack`（已核字节码）：
         * ```java
         * if (state.getValue(AXIS).isVertical())   // AXIS == Y
         *     return super.getDrops(...);          // 方块自己的物品 = gearbox
         * return List.of(new ItemStack(AllItems.VERTICAL_GEARBOX));
         * ```
         * 即：`AXIS = Y`（水平十字）掉 `gearbox`；`AXIS = X/Z`（竖十字）掉 `vertical_gearbox`。
         *
         * @param axis 该方块的自转轴（= 方块 AXIS 属性）
         */
        fun gearboxItemIdFor(axis: GearAxis): String =
            if (axis == GearAxis.Y) "gearbox" else "vertical_gearbox"

        /**
         * **竖十字齿轮箱**的放置轴：把 `AXIS` 定成垂直于"已有轴邻居 / 玩家朝向"的水平轴。
         *
         * 逐句对齐 `VerticalGearboxItem.updateCustomBlockEntityTag`（已核字节码）。
         * 原版先由 `GearboxBlock.getStateForPlacement` 把 `AXIS` 置成 `Y`，随后该方法在
         * `level.setBlockAndUpdate` 里改写 `AXIS`：
         * ```java
         * Direction.Axis candidate = null;
         * for (Direction d : Iterate.horizontalDirections) {
         *     BlockState s = level.getBlockState(pos.relative(d));
         *     if (!(s.getBlock() instanceof IRotate)) continue;
         *     if (!((IRotate) s.getBlock()).hasShaftTowards(level, pos.relative(d), s, d.getOpposite())) continue;
         *     if (candidate != null && candidate != d.getAxis()) { candidate = null; break; }  // 两个水平轴都有 → 歧义
         *     candidate = d.getAxis();
         * }
         * Direction.Axis axis = candidate == null
         *     ? player.getDirection().getClockWise().getAxis()
         *     : (candidate == Direction.Axis.X ? Direction.Axis.Z : Direction.Axis.X);
         * ```
         *
         * 两个要点：
         * 1. 只扫**水平**四邻，且要求邻居**朝本格**有轴（`hasShaftTowards(..., d.getOpposite())`），
         *    所以相邻的竖轴件（轴沿 Y）不参与判定；
         * 2. 取到候选轴后用的是它的**垂直轴**（X↔Z 互换）：半轴垂直于 `AXIS`，
         *    把 `AXIS` 放在候选轴的垂直方向上，那根已有的轴才会正好落在半轴上。
         *    `player.getDirection().getClockWise().getAxis()` 化简后同样是"玩家朝向轴的垂直轴"
         *    （朝北/南 → X，朝东/西 → Z），因此两条分支可以合并成 [perpendicularHorizontal]。
         *
         * @param playerFacing 玩家的**水平**朝向；非水平时按 NORTH 处理（原版此分支也只处理水平朝向）
         * @param neighbourShaftAxes 水平四邻中"朝本格有轴"的邻居各自的轴（可重复、可含 Y，本方法会过滤）
         * @return 放置用的 (clip, 轴)；clip 由 [clipFor] 按轴给出
         */
        fun verticalGearboxPlacement(
            playerFacing: org.bukkit.block.BlockFace,
            neighbourShaftAxes: Collection<GearAxis>,
        ): Pair<String, GearAxis> {
            val horizontal = neighbourShaftAxes.filter { it.isHorizontal }.distinct()
            val axis = if (horizontal.size == 1) {
                perpendicularHorizontal(horizontal.single())
            } else {
                // 没有候选，或两个水平轴都有（原版把 candidate 置 null 后同样落到玩家朝向）
                perpendicularHorizontal(horizontalAxisOf(playerFacing))
            }
            return clipFor(axis) to axis
        }

        /** 水平轴的垂直水平轴：X↔Z。传 Y 时按 X→Z 的口径兜底（调用方已过滤）。 */
        private fun perpendicularHorizontal(axis: GearAxis): GearAxis =
            if (axis == GearAxis.X) GearAxis.Z else GearAxis.X

        /** 玩家水平朝向所在的轴；朝向非水平时按 NORTH（= Z）处理。 */
        private fun horizontalAxisOf(playerFacing: org.bukkit.block.BlockFace): GearAxis =
            when (playerFacing) {
                org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST -> GearAxis.X
                else -> GearAxis.Z
            }

        /**
         * 按放置面决定用哪个朝向的模型。
         *
         * 口径与 Create 的 blockstate 一致：默认（放地面/顶面）轴沿 Y；
         * 贴东/西墙时轴沿 X；贴南/北墙时轴沿 Z。
         * 横放由预先生成的旋转模型实现（`<基准模型名>_x` / `_z`）。
         *
         * 朝向推导统一交给 [GearAxis.of]，本方法只做面 → 轴的转换，
         * 避免两处各自维护一份映射。
         *
         * @param ceId 该方块的 CE id（encased 变体必须传各自的，不能退回基础件的模型）
         */
        fun orientedModelId(ceId: String, face: org.bukkit.block.BlockFace): String =
            orientedModelId(ceId, GearAxis.of(face))

        /**
         * 按轴向取模型 ID。
         *
         * **一个模型覆盖三个轴向**：三种朝向不再各存一份几何，而是靠 clip 里的
         * 父骨骼旋转来摆朝向（见 [clipFor] 与 tools/merge_gear_axes.py）。
         * 这样 10 种齿轮只需 10 个模型文件，而不是 30 个。
         *
         * @param ceId 该方块的 CE id（encased 变体必须传各自的，不能退回基础件的模型）
         * @param axis 自转轴方向；本方法返回值与轴向**无关**，保留参数是为了调用方语义完整
         */
        @Suppress("UNUSED_PARAMETER")
        fun orientedModelId(ceId: String, axis: GearAxis): String = baseModelIdOf(ceId)

        /**
         * 按轴向取播放的 clip 名。
         *
         * 骨骼结构：`root`（朝向层）→ `spin`（自转层）→ 元素。
         * root 的固定旋转决定自转轴：Y 轴不转，X 轴绕 Z 转 90°，Z 轴绕 X 转 90°。
         * 子骨骼的自转轴跟着父骨骼走，所以同一个自转动画在三个 clip 里
         * 分别表现为绕世界 Y / X / Z 旋转。
         *
         * @param axis 自转轴方向
         */
        fun clipFor(axis: GearAxis): String = when (axis) {
            GearAxis.Y -> "spin"
            GearAxis.X -> "spin_x"
            GearAxis.Z -> "spin_z"
        }

        /**
         * 反转变体后缀。
         *
         * **方向为什么由 clip 变体表达，而不是给 `AnimationModifier.speed` 传负数**：
         * 旧版模型 3.6.0 的 `TreeIterator` 把关键帧间隔算成
         * `time = 关键帧时间 / speed`（字节码 `AnimationStateHandler$TreeIterator.next()`），
         * 再取 `delay = round(40 × (time + 0.001))`。speed 为负时 `time` 变负、`delay ≤ 0` 恒成立，
         * 于是每个 模型 tick（25 ms）都被判成"关键帧结束"，动画被一路推着**正向快进** ——
         * 那不是反转，是 40 倍速正转。所以方向必须进 clip 名，`speed` 永远取绝对值。
         */
        const val REV_SUFFIX: String = "_rev"

        /**
         * 啮合相位变体后缀：`0` → 无后缀，`11.25` → `_p1125`，`22.5` → `_p225`。
         *
         * 三个值就是 `RotationDrive.meshPhase` 的全部返回值（见那里的推导：它与接触方向无关，
         * 只取决于垂直轴平面内坐标和的奇偶与齿轮大小）。模型侧为这三种错位各存一份 clip，
         * 播放时按实际相位挑一份，所以**同一个模型既能摆成小齿轮也能咬合大齿轮**。
         *
         * 用容差比较而不是 `==`：调用方传的是 Double，11.25 / 22.5 虽然都能被二进制精确表示，
         * 但只要有一处做了除法或百分比换算就会带上 1e-15 级误差，而这里容差大 9 个数量级，
         * 不会把 22.5 误判成 0。
         */
        fun phaseSuffix(phase: Double): String = when {
            kotlin.math.abs(phase - 22.5) < PHASE_EPSILON -> "_p225"
            kotlin.math.abs(phase - 11.25) < PHASE_EPSILON -> "_p1125"
            else -> ""
        }

        /** 相位比较容差（度）。远小于相邻两档的间距 11.25，又远大于浮点误差。 */
        private const val PHASE_EPSILON: Double = 1.0e-6

        /**
         * 本次要播放的 clip 变体名。命名规则（模型侧同口径生成）：
         *
         * ```
         * <base>                 相位 0°、正转
         * <base>_p225            相位 22.5°、正转
         * <base>_p1125           相位 11.25°、正转
         * <base>_rev             相位 0°、反转
         * <base>_p225_rev        相位 22.5°、反转
         * <base>_p1125_rev       相位 11.25°、反转
         * ```
         *
         * 只有 [needsPhaseVariants] 的类型才会带上相位后缀 —— 非齿轮件的模型里只有
         * `<base>` 与 `<base>_rev` 两个变体，给它加 `_p225` 会 `animate` 失败（该件不动）。
         *
         * @param base 基准 clip（[clipFor] / [directionalClipFor] 的结果，锚点上存的就是它）
         * @param type 该锚点的类型；认不出（null）时按"没有相位变体"处理，最保守
         * @param phase `RotationDrive.meshPhase` 的返回值（度）
         * @param reversed 该件在世界里的转向是否为负
         */
        fun clipVariant(base: String, type: GearType?, phase: Double, reversed: Boolean): String = buildString {
            append(base)
            if (type != null && type.needsPhaseVariants) append(phaseSuffix(phase))
            if (reversed) append(REV_SUFFIX)
        }

        /**
         * 手摇曲柄按**对接方向**取 clip（见 tools/gen_hand_crank.py 的 CLIPS）。
         *
         * 曲柄只有一端有轴，同一轴向的两侧姿态互为镜像，所以不能像齿轮那样只按轴向取 clip。
         *
         * @param attach 曲柄对接端指向的方向（地面放置 = DOWN，挂顶 = UP，贴东墙 = EAST…）
         */
        @Deprecated("改名为 directionalClipFor（单向部件通用）", ReplaceWith("directionalClipFor(attach)"))
        fun crankClipFor(attach: org.bukkit.block.BlockFace): String = directionalClipFor(attach)

        /**
         * 单向部件（只有一端是轴：曲柄 / 马达 / 鼓风机 / 钻头 / 锯 / 搅拌器 / 石磨）
         * 按**背面（接轴端）朝向**取 6 方向 clip。
         *
         * 同一轴向的两侧姿态互为镜像，所以不能像齿轮那样只按轴向取 clip。
         * 映射与 [shaftDirOfClip] 互逆（`spin_z` 对应 NORTH、即 -Z，沿用曲柄 clip 的历史口径）。
         *
         * @param attach 接轴端指向的方向（地面放置 = DOWN，挂顶 = UP，贴东墙 = EAST…）
         */
        fun directionalClipFor(attach: org.bukkit.block.BlockFace): String = when (attach) {
            org.bukkit.block.BlockFace.UP -> "spin_up"
            org.bukkit.block.BlockFace.EAST -> "spin_x"
            org.bukkit.block.BlockFace.WEST -> "spin_neg_x"
            org.bukkit.block.BlockFace.NORTH -> "spin_z"
            org.bukkit.block.BlockFace.SOUTH -> "spin_neg_z"
            else -> "spin"
        }

        /**
         * 由 6 方向 clip 反推接轴端朝向（单位向量），与 [directionalClipFor] 互逆。
         * 不认识的 clip 返回 null。
         */
        fun shaftDirOfClip(clip: String): Triple<Int, Int, Int>? = when (clip) {
            "spin" -> Triple(0, -1, 0)
            "spin_up" -> Triple(0, 1, 0)
            "spin_x" -> Triple(1, 0, 0)
            "spin_neg_x" -> Triple(-1, 0, 0)
            "spin_z" -> Triple(0, 0, -1)
            "spin_neg_z" -> Triple(0, 0, 1)
            else -> null
        }

        /**
         * 传动求解用的**出轴朝向**：clip 记录的是安装面（[shaftDirOfClip]），多数单向件的轴就在
         * 安装面那一侧（Create `hasShaftTowards(face) = face == FACING.opposite`）。
         *
         * 创造马达例外：Create `CreativeMotorBlock.hasShaftTowards(face) = face == FACING`，
         * 而放置时 `FACING = 视线方向.opposite`，即轴背离安装面（地面放置轴朝上）。
         * 外壳模型（`creative_motor/item.json` 的 Axis 在 +Z 端，地面变体转到 +Y）也是这样。
         * 所以马达取 clip 安装面的反方向。
         */
        fun shaftDirOf(type: GearType, clip: String): Triple<Int, Int, Int>? {
            val attach = shaftDirOfClip(clip) ?: return null
            return if (type == CREATIVE_MOTOR) Triple(-attach.first, -attach.second, -attach.third) else attach
        }

        /** 单位向量 → BlockFace（只认 6 个正交方向）。 */
        fun faceOf(dir: Triple<Int, Int, Int>): org.bukkit.block.BlockFace = when (dir) {
            Triple(0, 1, 0) -> org.bukkit.block.BlockFace.UP
            Triple(1, 0, 0) -> org.bukkit.block.BlockFace.EAST
            Triple(-1, 0, 0) -> org.bukkit.block.BlockFace.WEST
            Triple(0, 0, -1) -> org.bukkit.block.BlockFace.NORTH
            Triple(0, 0, 1) -> org.bukkit.block.BlockFace.SOUTH
            else -> org.bukkit.block.BlockFace.DOWN
        }

        /**
         * 放置时的 (clip, 轴向)。
         *
         * - 单向件：背面朝向点击面，即 `directionalClipFor(clickedFace.oppositeFace)`，与曲柄同口径；
         *   mixer / millstone 的背面固定（[fixedShaftDir]），与点击面无关、轴恒为 Y；
         * - 曲柄沿用自己的对接口径；
         * - 其余（齿轮 / 贯通件）按轴向取 [clipFor]。
         */
        fun placementClip(type: GearType, clickedFace: org.bukkit.block.BlockFace): Pair<String, GearAxis> {
            if (type.shaftEnds == ShaftEnds.BACK) {
                val fixed = type.fixedShaftDir
                if (fixed != null) return directionalClipFor(faceOf(fixed)) to GearAxis.Y
                val attach = clickedFace.oppositeFace
                return directionalClipFor(attach) to GearAxis.of(attach)
            }
            if (type == CRANK) return directionalClipFor(clickedFace.oppositeFace) to GearAxis.of(clickedFace)
            val axis = GearAxis.of(clickedFace)
            return clipFor(axis) to axis
        }

        /**
         * [horizontalByFacing] 部件按玩家水平朝向取 (clip, 轴)：朝南北 → Z，朝东西 → X。
         * 与 CE 外壳 `rotation: four` 随 yaw 转的口径一致。
         */
        fun horizontalClipFor(playerFacing: org.bukkit.block.BlockFace): Pair<String, GearAxis> {
            val a = if (playerFacing == org.bukkit.block.BlockFace.NORTH || playerFacing == org.bukkit.block.BlockFace.SOUTH) {
                GearAxis.Z
            } else {
                GearAxis.X
            }
            return clipFor(a) to a
        }

        /**
         * [backByFacing] 单向件的 (clip, 轴)。
         *
         * 家具 yaw = 玩家 yaw + 180 → 正面朝向玩家，背面朝玩家视线方向，
         * 即接轴端 = [playerFacing]（水平四向）。
         */
        fun facingBackClipFor(playerFacing: org.bukkit.block.BlockFace): Pair<String, GearAxis> =
            directionalClipFor(playerFacing) to GearAxis.of(playerFacing)

        /** 创造马达的应力系数（SU/RPM），对齐 Create `CStress` 默认 16384。 */
        const val CREATIVE_CAPACITY_SU = 16384.0

        /**
         * 传动件允许的最高转速（RPM），**默认值**对齐 Create 的
         * `CKinetics.maxRotationSpeed`（默认 256，下限 64）。
         *
         * 为什么要有上限：Create 里超过上限的传动件会被**直接拆掉**
         * （`RotationPropagator` 算出 `tooFast = |传入转速| > max || |传出转速| > max`
         * 后调 `level.destroyBlock(pos, true)`），
         * 这是“齿轮咬太猛会炸”的官方语义，也是本插件原先缺的那道闸门。
         *
         * 注意这里只是**出厂默认值**：实际生效的上限由
         * `config.yml` 的 `max-rotation-speed` 决定（见
         * [com.linmumua.mucreate.MuCreateSettings.maxRotationSpeed]），
         * 本常量只用作该配置项的缺省值与下限基准。
         */
        const val MAX_RPM = 256.0

        /**
         * 最高转速的**下限**（RPM），对齐 Create 的同一配置项（`ConfigInt` 的 min 为 64）。
         *
         * 为什么要卡下限：Create 允许服主调低上限，但不会低于 64 ——
         * 低于它连小齿轮的基准转速 32 RPM 经一级“大带小”增速（×2 = 64）都撑不住，
         * 整张网会一放上去就自毁，那不是可玩的设定。
         */
        const val MIN_MAX_RPM = 64.0
    }
}
