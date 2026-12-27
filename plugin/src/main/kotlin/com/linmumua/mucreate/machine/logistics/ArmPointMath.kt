package com.linmumua.mucreate.machine.logistics

import kotlin.math.abs
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Chest

/**
 * 机械臂取放点可视化的纯计算（边框尺寸 / 目标盒适配 / 角色循环 / 点击判定 / 淡入淡出），便于单测。
 *
 * ## 视觉口径（第十九轮修订）
 *
 * - **一个取放点一个展示实体**（不是每条边一个实体）：贴 CE 物品
 *   `create:armmode_point_input`（TAKE 淡蓝 `#7FCDE0`）/ `create:armmode_point_output`
 *   （DEPOSIT 淡黄 `#DDD9A6`），模型是 **16×16×16 像素的满立方体 + 1 像素棱边纹理**；
 * - **按目标真实模型范围缩放**：世界 AABB 由 [ArmTargetBounds] 解析（真实 JSON `elements`，
 *   允许越过一格），本对象只做「AABB → `Transformation.scale` + `translation`」的纯换算，
 *   **不再**把高度钉在 13/16、也不拿碰撞箱冒充模型；
 * - **外扩 1 像素**（[OUTLINE_PAD]）：边框贴住模型表面但不与面共面，避免 z-fighting。
 *
 * ## 交互（第十九轮修订）
 *
 * - **右键**：未选 → TAKE（淡蓝）→ DEPOSIT（淡黄）→ TAKE，**永不自带取消**；
 * - **左键**：删除该点（待选与已登记都能删）；
 * - 状态本身在 [ArmSelection] / [ArmPointSelectionStore]，本对象只提供纯映射。
 *
 * ## 历史口径（仍然保留）
 *
 * [PIXEL] / [SIZE_BLOCKS] / [FLAT_SCALE_Y] / [SURFACE_Y] / [displayY] 是十四~十八轮「扁平贴片」
 * 版本的常量，当时的做法是把 16×16 贴图压到 1/16 高。第十九轮改成真实模型盒之后，
 * **盒的尺寸不再用这些常量**，但它们仍然是「一个模型像素 = 1/16 格」这一换算的事实来源，
 * 且既有回归用例钉住它们，所以保留而不是删掉。
 *
 * 本对象只做纯函数，实体读写与发包在 [ArmPointFeature]。
 *
 * @author linmumua
 */
object ArmPointMath {

    // ---------------------------------------------------------------- 历史常量（扁平贴片口径）

    /** 模型的设计边长（像素）。每面 16px。 */
    const val PIXEL = 16.0

    /** 16px / 16 = 1 格：模型占满一格时的边长。 */
    const val SIZE_BLOCKS = PIXEL / 16.0

    /** 置物台台面高度（`BeltMath.SURFACE_Y` 同口径），扁平贴片时代用它定 y。 */
    const val SURFACE_Y = 13.0 / 16.0

    /** 扁平贴片相对台面再抬一点，避免与台面共面闪烁。 */
    const val SURFACE_LIFT = 0.002

    /** 扁平贴片时代的竖直压缩系数（1/16）。**盒路径不再使用**，仅为既有断言保留。 */
    const val FLAT_SCALE_Y = 1.0 / 16.0

    // ---------------------------------------------------------------- 边框（模型盒口径）

    /**
     * 边框相对真实模型向外扩的量（格）。
     *
     * 1 模型像素 = 1/16 格，纹理的棱边正好 1px 宽，所以外扩 1px 后棱边贴着模型外表面，
     * 既包住目标、又不和模型面共面。
     */
    const val OUTLINE_PAD = 1.0 / 16.0

    /**
     * 单轴最小尺寸（格）。
     *
     * 置物台台面、斜带这类模型某一轴可能是 0（纯平面），scale=0 会让实体在客户端不可见；
     * 给 1px 下限保证框还在，同时**不**把平面目标伪造成整格。
     */
    const val MIN_AXIS_SIZE = 1.0 / 16.0

    /** 淡入 / 淡出时长（tick）。 */
    const val FADE_TICKS = 8

    /** 淡入起始缩放（出现时从 0.6 弹到 1.0）。 */
    const val POP_FROM = 0.6

    /** 资源路径（纹理口径，供资源组核对）。 */
    const val INPUT_TEXTURE = "/armmode/point_input.png"
    const val OUTPUT_TEXTURE = "/armmode/point_output.png"

    /** 取放点边框的 CE 物品 id：TAKE 淡蓝 / DEPOSIT 淡黄。 */
    const val POINT_INPUT_ITEM = "armmode_point_input"
    const val POINT_OUTPUT_ITEM = "armmode_point_output"

    // ---------------------------------------------------------------- 点的标识

    /** 一个取放点的展示标识（输入 / 输出 + 坐标）。 */
    data class PointRef(val input: Boolean, val pos: BPos) {
        fun encode() = "${if (input) "in" else "out"}|${pos.encode()}"
    }

    /** [PointRef] → 两态角色（`input == true` 就是 TAKE）。 */
    fun roleOf(ref: PointRef): ArmPointSelection.Role = ArmPointSelection.Role.ofInput(ref.input)

    /** 两态角色 → [PointRef]。 */
    fun refOf(role: ArmPointSelection.Role, pos: BPos): PointRef = PointRef(role.isInput, pos)

    /** 该角色用哪个 CE 物品（边框颜色靠换物品，不靠染色）。 */
    fun itemOf(role: ArmPointSelection.Role): String =
        if (role == ArmPointSelection.Role.TAKE) POINT_INPUT_ITEM else POINT_OUTPUT_ITEM

    fun itemOf(input: Boolean): String = itemOf(ArmPointSelection.Role.ofInput(input))

    /** 贴图路径：输入淡蓝 / 输出淡黄（历史口径，资源组核对用）。 */
    fun textureOf(input: Boolean): String = if (input) INPUT_TEXTURE else OUTPUT_TEXTURE

    /**
     * 列出该机械臂的全部取放点（输入在前、输出在后，各自保持登记顺序）。
     *
     * 「有多少个显示多少个」：不做去重、不做上限裁剪。同一格同时登记成输入与输出时会出现
     * 两个 ref（旧存档可能这样），展示层按两片框画，删除时按格一并清掉。
     */
    fun pointsOf(targets: ArmTargets): List<PointRef> =
        targets.inputs.map { PointRef(true, it) } + targets.outputs.map { PointRef(false, it) }

    // ---------------------------------------------------------------- 目标盒 → 变换

    /** 轴对齐包围盒（世界坐标，单位 = 格）。 */
    data class Box(
        val minX: Double, val minY: Double, val minZ: Double,
        val maxX: Double, val maxY: Double, val maxZ: Double,
    ) {
        val sizeX: Double get() = maxX - minX
        val sizeY: Double get() = maxY - minY
        val sizeZ: Double get() = maxZ - minZ
        val centerX: Double get() = (minX + maxX) / 2.0
        val centerY: Double get() = (minY + maxY) / 2.0
        val centerZ: Double get() = (minZ + maxZ) / 2.0
        val isEmpty: Boolean get() = maxX < minX || maxY < minY || maxZ < minZ

        /** 各方向外扩 [by] 格（负值 = 收缩）。 */
        fun expanded(by: Double): Box =
            Box(minX - by, minY - by, minZ - by, maxX + by, maxY + by, maxZ + by)
    }

    /**
     * 展示实体的变换：`scale` = 盒尺寸，`translation` = 盒中心 − 实体原点。
     *
     * 模型的 0..16px 以**实体原点为中心**（即 −0.5..+0.5 格），所以 scale 直接等于目标尺寸（格）；
     * 变换按 `translate ∘ scale` 作用于模型顶点，因此缩放的锚点是实体原点、再整体平移到盒中心。
     */
    data class BoxFit(
        val scaleX: Double, val scaleY: Double, val scaleZ: Double,
        val translationX: Double, val translationY: Double, val translationZ: Double,
    ) {
        /** 淡入淡出：只缩尺寸，中心不动（translation 不参与缩放）。 */
        fun scaled(k: Double): BoxFit = copy(
            scaleX = scaleX * k,
            scaleY = scaleY * k,
            scaleZ = scaleZ * k,
        )
    }

    /** 展示实体原点：格中心（**不随 bounds 变动**，因此改框只发 metadata，不产生 teleport）。 */
    fun originX(pos: BPos): Double = pos.x + 0.5
    fun originY(pos: BPos): Double = pos.y + 0.5
    fun originZ(pos: BPos): Double = pos.z + 0.5

    /**
     * 把一个世界 AABB 适配到以 [pos] 格中心为原点的展示实体上。
     *
     * @param pad 向外扩（格），默认 [OUTLINE_PAD]
     * @return `null` = 空盒（调用方不应画框，也不许伪造满格）
     */
    fun fit(box: Box, pos: BPos, pad: Double = OUTLINE_PAD): BoxFit? =
        fit(box, originX(pos), originY(pos), originZ(pos), pad)

    fun fit(box: Box, originX: Double, originY: Double, originZ: Double, pad: Double = OUTLINE_PAD): BoxFit? {
        if (box.isEmpty) return null
        val b = box.expanded(pad)
        val sx = b.sizeX.coerceAtLeast(MIN_AXIS_SIZE)
        val sy = b.sizeY.coerceAtLeast(MIN_AXIS_SIZE)
        val sz = b.sizeZ.coerceAtLeast(MIN_AXIS_SIZE)
        return BoxFit(
            scaleX = sx,
            scaleY = sy,
            scaleZ = sz,
            translationX = b.centerX - originX,
            translationY = b.centerY - originY,
            translationZ = b.centerZ - originZ,
        )
    }

    // ---------------------------------------------------------------- 目标 → 模型

    /**
     * 目标模型解析的输入（纯数据；由 [ArmPointFeature] 转成 [ArmTargetBounds.Target]）。
     *
     * @param ceId CE 完整 id（含命名空间），如 `create:depot`
     * @param variant CE furniture 变体名；`null` = 交给解析器取 `ground` 再退首个含 item_display 的
     * @param yawDegrees 放置朝向（Bukkit yaw，南 0 / 西 90 / 北 180 / 东 270，已 snap 到 90°）
     * @param yawKnown false = 这一格拿不到持久朝向（传送带 / 漏斗），解析器不得替我们猜
     * @param blockModel true = 真方块模型（原版容器），像素直接 /16，不做 NONE context 居中
     */
    data class TargetSpec(
        val ceId: String,
        val variant: String? = null,
        val yawDegrees: Float = 0f,
        val yawKnown: Boolean = true,
        val blockModel: Boolean = false,
        /** 该格是否为双箱的一半（`ChestBlock.TYPE != SINGLE`）。只有箱子有意义。 */
        val chestDouble: Boolean = false,
    )

    /**
     * 原版方块朝向 → Bukkit yaw。
     *
     * 箱子渲染是**绕方块中心**按这个 yaw 旋转的（见 `ChestGeometry.closedSingleWorld`），
     * 口径与项目其它朝向一致：**南 0 / 西 90 / 北 180 / 东 270**。
     *
     * @return `null` = 这个朝向没有可映射的 yaw（上/下/斜向），**不要**退回 0° 猜
     */
    fun yawOf(facing: BlockFace): Float? = when (facing) {
        BlockFace.SOUTH -> 0f
        BlockFace.WEST -> 90f
        BlockFace.NORTH -> 180f
        BlockFace.EAST -> 270f
        else -> null
    }

    /** 箱子类型 → 是否双箱的一半（LEFT / RIGHT 都是）。 */
    fun isDoubleChest(type: Chest.Type): Boolean = type != Chest.Type.SINGLE

    /** 这些 id 是"方块实体渲染的箱子"，其朝向必须从方块数据来（不能沿用机械件的持久 yaw）。 */
    fun isChestId(blockId: String): Boolean =
        blockId == "minecraft:chest" || blockId == "minecraft:trapped_chest"

    /**
     * **原版方块**的目标规格（纯函数，接线处直接调用）。
     *
     * 为什么单独一条：箱子的朝向与"是否双箱"只在 `ChestBlock` 方块数据里，拿不到就等于未知，
     * 必须回 [null] 让调用方转 `Unknown`，**不许**猜成 0° / 单箱。
     *
     * @param blockId 方块 id（如 `minecraft:chest`）
     * @param facing 方块朝向；拿不到传 `null`
     * @param chestType 箱子类型；非箱子方块传 `null`
     * @return `null` = 无法确定（箱子朝向映射不出来 / 缺少朝向）
     */
    fun specForVanilla(blockId: String, facing: BlockFace?, chestType: Chest.Type?): TargetSpec? {
        val chest = chestType != null || isChestId(blockId)
        if (chest) {
            val yaw = facing?.let { yawOf(it) } ?: return null
            return TargetSpec(
                ceId = blockId,
                yawDegrees = yaw,
                yawKnown = true,
                blockModel = true,
                chestDouble = chestType?.let { isDoubleChest(it) } ?: false,
            )
        }
        // 非箱子原版方块：朝向可缺（大多数方块模型与朝向无关），如实标记 yawKnown
        val yaw = facing?.let { yawOf(it) }
        return TargetSpec(
            ceId = blockId,
            yawDegrees = yaw ?: 0f,
            yawKnown = yaw != null,
            blockModel = true,
        )
    }

    /**
     * 按**物流件登记身份**给出目标模型规格（CE 载体 / furniture）。
     *
     * ⚠ 原版方块**不要**走这条：它的朝向与"是否双箱"只在方块数据里，
     * 必须用 [specForVanilla]（否则箱子会被画成 0° 单箱）。这里 `kind == null` 直接返回
     * `null`，就是为了让误用当场失败、而不是悄悄画出歪框。
     *
     * @param kind [LogisticsStore.kindAt] 的结果（`depot` / `belt` / `funnel` / `chute`）
     * @param brass 漏斗是否为黄铜漏斗（只有 `kind == "funnel"` 时有效）
     * @param yaw 该格持久朝向；拿不到传 `null`
     * @return `null` = 不是物流件（原版方块请用 [specForVanilla]）
     */
    fun specFor(kind: String?, brass: Boolean, yaw: Float?): TargetSpec? =
        when (kind) {
            "depot" -> TargetSpec("create:depot", yawDegrees = yaw ?: 0f, yawKnown = yaw != null)
            "chute" -> TargetSpec("create:chute", yawDegrees = yaw ?: 0f, yawKnown = yaw != null)
            "belt" -> TargetSpec("create:belt", yawDegrees = yaw ?: 0f, yawKnown = yaw != null)
            "funnel" -> TargetSpec(
                if (brass) "create:brass_funnel" else "create:andesite_funnel",
                yawDegrees = yaw ?: 0f,
                yawKnown = yaw != null,
            )
            else -> null
        }

    // ---------------------------------------------------------------- 历史布局函数

    /** 扁平贴片时代的世界 y：格底 + 台面 + 防共面抬升。盒路径用 [fit]，不再用它。 */
    fun displayY(pos: BPos): Double = pos.y + SURFACE_Y + SURFACE_LIFT

    /**
     * 淡入淡出的缩放系数（1 tick 一步，客户端插值补间）。
     *
     * @param ageTicks 实体已存在多少 tick（0 = 刚生成）
     * @param fadingOut true = 正在消失
     */
    fun scaleAt(ageTicks: Int, fadingOut: Boolean): Double {
        val t = (ageTicks.toDouble() / FADE_TICKS).coerceIn(0.0, 1.0)
        // 出现：POP_FROM → 1.0 的 ease-out；消失：1.0 → 0 的线性
        return if (fadingOut) 1.0 - t else POP_FROM + (1.0 - POP_FROM) * (1.0 - (1.0 - t) * (1.0 - t))
    }

    /** 淡出是否已经结束（结束时移除实体）。 */
    fun fadeOutDone(ageTicks: Int): Boolean = ageTicks >= FADE_TICKS

    // ---------------------------------------------------------------- 登记/判定

    /**
     * 右键切换：输入 ↔ 输出（两态，永不取消）。
     *
     * 展示实体贴的是 [POINT_INPUT_ITEM]（淡蓝）/ [POINT_OUTPUT_ITEM]（淡黄），切换后 `PointRef`
     * 的 `input` 变了，[pointsOf] 给出的集合随之变化 —— 旧颜色的实体淡出、新颜色的实体弹入。
     */
    fun toggled(ref: PointRef): PointRef = ref.copy(input = !ref.input)

    /**
     * 该格登记在哪个机械臂名下（同世界，距离最近的一台）；没登记返回 null。
     *
     * 取放点的编辑（右键切换 / 左键删除）必须先定位到所属机械臂，才能改对那条登记。
     */
    fun armOwning(arms: Map<BPos, ArmTargets>, p: BPos): BPos? =
        arms.entries.asSequence()
            .filter { it.key.world == p.world && (p in it.value.inputs || p in it.value.outputs) }
            .minByOrNull { it.key.distSq(p) }
            ?.key

    /**
     * 该点是否在机械臂作用范围内（原版 `mechanicalArmRange` = 5 格，欧氏距离）。
     *
     * 选点 / 绑定 / 展示都用它：范围外的点既不显示，也不允许绑定（玩家看不见的东西不该被误绑）。
     */
    fun inRange(arm: BPos, p: BPos, range: Int = LogisticsWorld.ARM_RANGE): Boolean =
        p.distSq(arm) <= range * range

    /** 两个坐标是否同一格（纯函数，避免各处各写一遍 x/y/z 比较）。 */
    fun sameCell(a: BPos, b: BPos): Boolean =
        a.world == b.world && a.x == b.x && a.y == b.y && a.z == b.z

    /** 可见性过滤：只有该玩家自己能看到自己的点（其他人一律不可见）。 */
    fun visibleTo(viewerUuid: java.util.UUID, ownerUuid: java.util.UUID): Boolean = viewerUuid == ownerUuid

    /** 浮点比较（布局单测用）。 */
    fun approx(a: Double, b: Double, eps: Double = 1e-9): Boolean = abs(a - b) <= eps
}
