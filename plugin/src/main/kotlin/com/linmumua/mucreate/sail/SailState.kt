package com.linmumua.mucreate.sail

import com.linmumua.mucreate.gear.GearAxis
import org.bukkit.block.BlockFace

/**
 * 帆的身份 / 颜色 / 六向 `normal` / 格位 —— 整个帆领域的**唯一**词汇表。
 *
 * ## 为什么要有这一层
 *
 * 帆在预览、实际放置、风车装配、旧家具迁移、锁定监听器五条链路上都要用到
 * 「这是哪一色的帆、朝哪一面、在哪一格」。此前每条链路各自拼字符串
 * （`create:${color}_sail`、`facingOfYaw`、`isSailId`），只要有一处口径不同，
 * 就会出现「预览摆正了、落下去差半格」这类只能进服才看得见的错。
 * 所以颜色、法线、格位**只在这里定义一次**。
 *
 * ## `normal` 的语义（本轮最容易搞错的一条）
 *
 * `normal` 是**模型可见面的法线**，即帆布朝外的那一面指向的方向。
 * 它**不是**安装侧，**不是**活版门 `facing`，也**不是**载体薄板所在的一侧。
 *
 * 六向载体的碰撞薄板恒在 `-normal` 一侧的 3/16 板内
 * （见 [SailGeometry.plateBox]）。把 `normal` 当成「板在哪一侧」会得到镜像的结果，
 * 表现就是整块差半格 —— 这正是本轮要修的那个错的形状。
 *
 * @author linmumua
 */
enum class SailNormal(
    /** CE 方块 `normal` 属性的取值名（与 CE `Direction` 枚举名同口径，全小写）。 */
    val ceValue: String,
) {
    UP("up"),
    DOWN("down"),
    NORTH("north"),
    SOUTH("south"),
    WEST("west"),
    EAST("east"),
    ;

    /** 等价的原版朝向。 */
    val blockFace: BlockFace
        get() = when (this) {
            UP -> BlockFace.UP
            DOWN -> BlockFace.DOWN
            NORTH -> BlockFace.NORTH
            SOUTH -> BlockFace.SOUTH
            WEST -> BlockFace.WEST
            EAST -> BlockFace.EAST
        }

    /** 法线所在的轴。竖向两态是 Y，横向四态是 X / Z。 */
    val axis: GearAxis
        get() = when (this) {
            UP, DOWN -> GearAxis.Y
            EAST, WEST -> GearAxis.X
            NORTH, SOUTH -> GearAxis.Z
        }

    /** 是否竖向（UP / DOWN）。竖向帆是「平面内的水平帆面」，横向帆是竖直帆面。 */
    val isVertical: Boolean
        get() = axis == GearAxis.Y

    /** 反法线。碰撞薄板恒在 `-normal` 一侧，见类注释。 */
    val opposite: SailNormal
        get() = when (this) {
            UP -> DOWN
            DOWN -> UP
            NORTH -> SOUTH
            SOUTH -> NORTH
            WEST -> EAST
            EAST -> WEST
        }

    /** 沿本轴的单位步长（-1 / 0 / 1）。 */
    val stepX: Int get() = if (this == EAST) 1 else if (this == WEST) -1 else 0
    val stepY: Int get() = if (this == UP) 1 else if (this == DOWN) -1 else 0
    val stepZ: Int get() = if (this == SOUTH) 1 else if (this == NORTH) -1 else 0

    /**
     * 同一平面内的四条方向（法线轴上的两向被排除）。
     *
     * 与 Create `SailBlock.PlacementHelper` 的
     * `orderedByDistanceExceptAxis(pos, hit, FACING.getAxis())` 同口径：
     * 续放只在**同一个平面**里找四邻格，不允许顺着法线把帆摞成一叠。
     */
    val inPlaneNeighbours: List<SailNormal>
        get() = when (axis) {
            GearAxis.Y -> listOf(NORTH, SOUTH, WEST, EAST)
            GearAxis.X -> listOf(UP, DOWN, NORTH, SOUTH)
            GearAxis.Z -> listOf(UP, DOWN, WEST, EAST)
        }

    companion object {

        /** CE 属性取值名 → 法线；不认识返回 null（不猜）。 */
        fun fromCeValue(value: String?): SailNormal? =
            entries.firstOrNull { it.ceValue == value?.lowercase() }

        /** 原版朝向 → 法线；非六向（如 SELF）返回 null。 */
        fun fromBlockFace(face: BlockFace?): SailNormal? = when (face) {
            BlockFace.UP -> UP
            BlockFace.DOWN -> DOWN
            BlockFace.NORTH -> NORTH
            BlockFace.SOUTH -> SOUTH
            BlockFace.WEST -> WEST
            BlockFace.EAST -> EAST
            else -> null
        }
    }
}

/**
 * 帆的 16 色（Minecraft `DyeColor` 全量，顺序与 `DyeColor.values()` 一致）。
 *
 * 颜色即**方块身份**：`create:<color>_sail` 就是 CE 方块 id，所以颜色不需要逐格持久化 ——
 * 世界里那一格是哪个方块，就决定了它是哪一色。原版载体状态只有 6 个，16 色共享
 * （同模型不冲突，见 [SailCarrier]）。
 *
 * @author linmumua
 */
enum class SailColor(val id: String) {
    WHITE("white"),
    ORANGE("orange"),
    MAGENTA("magenta"),
    LIGHT_BLUE("light_blue"),
    YELLOW("yellow"),
    LIME("lime"),
    PINK("pink"),
    GRAY("gray"),
    LIGHT_GRAY("light_gray"),
    CYAN("cyan"),
    PURPLE("purple"),
    BLUE("blue"),
    BROWN("brown"),
    GREEN("green"),
    RED("red"),
    BLACK("black"),
    ;

    /** CE 方块 / 物品 id（不含命名空间）：`white_sail`。 */
    val ceId: String get() = "${id}_sail"

    /** 带命名空间的完整 id：`create:white_sail`。 */
    val itemId: String get() = "create:$ceId"

    companion object {

        /** 全部颜色 id，供测试与配置清单一处取用。 */
        val IDS: List<String> = entries.map { it.id }

        /** 颜色名 → 颜色；大小写不敏感，不认识返回 null。 */
        fun byId(id: String?): SailColor? {
            val want = id?.lowercase() ?: return null
            return entries.firstOrNull { it.id == want }
        }
    }
}

/**
 * 帆的身份：16 色之一，或帆框。
 *
 * 帆框（`create:sail_frame`）**保持独立身份**：它不是「某一色的帆」，
 * 而是在风车结构里同样算一片帆（`WINDMILL_SAILS` tag 成员）但视觉是空木框。
 * 用 sealed 而不是「可空颜色」，是为了让「忘了处理帆框」变成编译错误。
 *
 * @author linmumua
 */
sealed interface SailIdentity {

    /** CE 方块 / 物品 id（不含命名空间）。 */
    val ceId: String

    /** 带命名空间的完整 id。 */
    val itemId: String

    /** 染色帆。 */
    data class Colored(val color: SailColor) : SailIdentity {
        override val ceId: String get() = color.ceId
        override val itemId: String get() = color.itemId
    }

    /** 空帆框。 */
    data object Frame : SailIdentity {
        override val ceId: String get() = "sail_frame"
        override val itemId: String get() = "create:sail_frame"
    }

    companion object {

        /** CE 帆框 id（不含命名空间）。 */
        const val FRAME_ID: String = "sail_frame"

        /**
         * CE id → 身份；命名空间可带可不带（`create:white_sail` 与 `white_sail` 同判）。
         *
         * **用精确颜色集合而不是后缀匹配**：`blue_sail` 与 `light_blue_sail` 都以
         * `_sail` 结尾，只有先剥后缀再查 [SailColor] 才不会被 `light_blue` 骗到 `blue`。
         * 不是帆（`create:sail`、`create:shaft`）一律 null —— 不猜。
         */
        fun fromCeId(ceId: String?): SailIdentity? {
            val base = ceId?.substringAfter(':')?.lowercase() ?: return null
            if (base == FRAME_ID) return Frame
            val color = SailColor.byId(base.removeSuffix("_sail").takeIf { base.endsWith("_sail") })
            return color?.let { Colored(it) }
        }
    }
}

/**
 * 一格帆的完整记录：格位 + 身份 + 法线。
 *
 * ## 这不是持久化格式
 *
 * 世界里的**权威记录是方块本身**：`create:<color>_sail` 给出身份，`normal` 属性给出法线。
 * [SailRegistry] 只是它的运行期缓存（供传动求解、风车装配少走 CE 查询）。
 * [encode] / [decode] 仅用于风车装配快照与旧家具迁移日志这类**一次性**场合，
 * 不要拿它当世界数据的存储格式 —— 那会造出第二份可能漂移的真相。
 *
 * @author linmumua
 */
data class SailState(
    val x: Int,
    val y: Int,
    val z: Int,
    val identity: SailIdentity,
    val normal: SailNormal,
) {

    /** 该帆沿法线偏移 [steps] 格后的邻居格（不动身份）。 */
    fun offset(steps: Int): SailState =
        copy(x = x + normal.stepX * steps, y = y + normal.stepY * steps, z = z + normal.stepZ * steps)

    /** 紧凑编码：`white_sail|north`（身份用 CE id，法线用 [SailNormal.ceValue]）。 */
    fun encode(): String = "${identity.ceId}|${normal.ceValue}"

    companion object {

        /**
         * [encode] 的逆运算。
         *
         * @return 解析失败返回 null（身份或法线不认识时**不**回退到默认值：
         *   默认值会让一格坏数据被静默当成"白色朝上"，比报错更难查）
         */
        fun decode(x: Int, y: Int, z: Int, text: String?): SailState? {
            if (text == null) return null
            val parts = text.split('|')
            if (parts.size != 2) return null
            val identity = SailIdentity.fromCeId(parts[0]) ?: return null
            val normal = SailNormal.fromCeValue(parts[1]) ?: return null
            return SailState(x, y, z, identity, normal)
        }
    }
}
