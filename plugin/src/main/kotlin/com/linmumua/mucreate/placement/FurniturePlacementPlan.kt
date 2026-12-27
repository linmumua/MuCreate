package com.linmumua.mucreate.placement

import com.linmumua.mucreate.gear.GearAxis
import com.linmumua.mucreate.gear.GearType
import org.bukkit.block.BlockFace
import kotlin.math.roundToInt

/**
 * 家具放置的纯计算部分：落点、CE 变体、原点与 yaw、传动件朝向、点击路由。
 *
 * 全部不碰服务器状态，单测直接覆盖。真正落地见 [FurniturePlacer]。
 *
 * @author linmumua
 */
object FurniturePlacementPlan {

    /** CE 家具变体名（与 CE `AnchorType.variantName` 一致）。 */
    const val GROUND = "ground"
    const val WALL = "wall"
    const val CEILING = "ceiling"

    /** CE 家具已知的三个变体名。`currentVariant().name()` 落在集合外时不能做反推清理。 */
    val VARIANTS: Set<String> = setOf(GROUND, WALL, CEILING)

    /** 变体名是否为已知的 ground / wall / ceiling。 */
    fun isKnownVariant(variant: String?): Boolean = variant != null && variant in VARIANTS

    /**
     * CE 落地参数。
     *
     * @param variant CE 变体名
     * @param x / y / z 家具原点（世界坐标）
     * @param yaw 家具朝向（度）
     */
    data class CePose(val variant: String, val x: Double, val y: Double, val z: Double, val yaw: Float)

    /** 传动件的锚点朝向。 */
    data class Orientation(val clip: String, val axis: GearAxis)

    /** 被点击格沿点击面的外侧一格。 */
    fun outside(x: Int, y: Int, z: Int, face: BlockFace): Triple<Int, Int, Int> =
        Triple(x + face.modX, y + face.modY, z + face.modZ)

    /** 点击面 → 期望的 CE 变体（与 CE `FurnitureItemBehavior.place` 一致：UP 地面、DOWN 天花板、侧面贴墙）。 */
    fun variantFor(face: BlockFace): String = when (face) {
        BlockFace.UP -> GROUND
        BlockFace.DOWN -> CEILING
        else -> WALL
    }

    /**
     * 选变体：期望的变体不存在时退回 [GROUND]（只做了 ground 的家具，比如石磨 / 压机，
     * 点侧面也照样正放）；连 ground 都没有时取任意一个，仍没有返回 null。
     */
    fun chooseVariant(face: BlockFace, available: Set<String>): String? {
        val want = variantFor(face)
        return when {
            want in available -> want
            GROUND in available -> GROUND
            else -> available.firstOrNull()
        }
    }

    /**
     * 目标格 (tx, ty, tz) 上按 [variant] 放置时的原点与 yaw。
     *
     * 口径与 CE `FurnitureItemBehavior.place` + 本项目 CE 配置一致：
     * - ground：原点在格底面中心，yaw = 玩家 yaw + 180 并吸附到 90°（rotation: four）；
     * - ceiling：原点在格顶面中心，yaw 同 ground；
     * - wall：原点在**被点击格与目标格共用的那个面**的中心（高度取格心），yaw = 点击面朝向
     *   （CE `Direction.getYaw`：南 0、西 90、北 180、东 270）。
     *
     * @param face 点击面（从被点击格指向目标格）
     */
    fun pose(
        variant: String, tx: Int, ty: Int, tz: Int, face: BlockFace, playerYaw: Float,
        groundY: Double = ty.toDouble(),
    ): CePose = when (variant) {
        WALL -> CePose(
            WALL,
            tx + 0.5 - face.modX * 0.5, ty + 0.5, tz + 0.5 - face.modZ * 0.5,
            wallYaw(face),
        )
        CEILING -> CePose(CEILING, tx + 0.5, ty + 1.0, tz + 0.5, snapYaw(playerYaw + 180f))
        else -> CePose(GROUND, tx + 0.5, groundY, tz + 0.5, snapYaw(playerYaw + 180f))
    }

    /** 吸附到最近的 90°，结果落在 [0, 360)。 */
    fun snapYaw(yaw: Float): Float {
        val snapped = (yaw / 90f).roundToInt() * 90
        return (((snapped % 360) + 360) % 360).toFloat()
    }

    /** 贴墙 yaw：家具局部 +Z 指向外侧（与 CE `Direction.getYaw` 同口径）。 */
    fun wallYaw(outward: BlockFace): Float = when (outward) {
        BlockFace.SOUTH -> 0f
        BlockFace.WEST -> 90f
        BlockFace.NORTH -> 180f
        else -> 270f
    }

    /**
     * 传动件的 (clip, 轴向)：常规放置、按面放置、预览都走这一处，口径完全一致。
     *
     * - [GearType.horizontalByFacing]（压机 / 滑轮 / 活塞 / 表…）：轴取玩家朝向的水平轴；
     * - [GearType.backByFacing]（动力合成器）：接轴端取玩家朝向；
     * - **齿轮箱家族**：轴不由点击面决定（见下两段）；
     * - 其余：按点击面（[GearType.placementClip]，含单向件背面朝点击面、曲柄对接）。
     *
     * ## 齿轮箱家族的轴为什么不能看点击面
     *
     * `create:gearbox` 与 `create:vertical_gearbox` 放的是**同一个 CE 方块**
     * （`gearbox` 没有 `axis` 属性，竖十字只能由插件侧的锚点轴表达），因此两者的区别
     * **只存在于手持物品身份**里，方块面提供不了任何信息：
     *
     * 1. **竖型**（[isVerticalGearboxItem]）：轴取
     *    [GearType.verticalGearboxPlacement]（垂直于已有水平轴邻居 / 玩家朝向），
     *    与 `CustomBlockListener.onAttemptPlace` 的真实放置逐条同源；
     * 2. **普通型**：轴**恒为 Y**（水平十字）。
     *    这一条必须显式写出来 —— 落到通用 `placementClip` 分支就会按点击面取轴：
     *    贴东/西墙得 X、贴南/北墙得 Z。而 X/Z 正是竖型齿轮箱的形状，
     *    于是"把普通齿轮箱放在墙上"会被后续按竖型处理（clip 也换成竖的），
     *    预览与实放会一起错，且看起来都"有理"。
     *
     * @param heldCeId 主手物品的 CE id（不含命名空间）。只有它是竖型齿轮箱物品时才改写轴；
     *                 传 null 等价于"按方块身份放置"，即旧行为（仅齿轮箱家族受影响）
     * @param neighbourAxes 目标格**水平四邻**已登记传动件的轴（顺序无关，方法内会过滤 Y 与去重）。
     *                 调用方用**同一条内存登记表**查询（预览与实放都走 `registry.gearAt`），
     *                 不读方块，因此不存在跨区读取
     * @see GearType.verticalGearboxPlacement
     */
    fun orientation(
        type: GearType,
        face: BlockFace,
        playerFacing: BlockFace,
        heldCeId: String? = null,
        neighbourAxes: Collection<GearAxis> = emptyList(),
    ): Orientation {
        if (isVerticalGearboxItem(heldCeId)) {
            val (clip, axis) = GearType.verticalGearboxPlacement(playerFacing, neighbourAxes)
            return Orientation(clip, axis)
        }
        // 普通齿轮箱恒为水平十字：显式返回，绝不落到下面的"按点击面"分支。
        // 放在 vertical 判断之后、通用 else 之前，两条分支因此互斥且顺序无关。
        if (type == GearType.GEARBOX) {
            return Orientation(GearType.clipFor(GearAxis.Y), GearAxis.Y)
        }
        val (clip, axis) = when {
            type.horizontalByFacing -> GearType.horizontalClipFor(playerFacing)
            type.backByFacing -> GearType.facingBackClipFor(playerFacing)
            else -> GearType.placementClip(type, face)
        }
        return Orientation(clip, axis)
    }

    /**
     * 手持物是不是**竖型齿轮箱物品**（`create:vertical_gearbox`）。
     *
     * 判据取物品身份而不是方块身份：CE 的 `gearbox` 与 `vertical_gearbox` 放的是**同一个方块**，
     * 方块 id 到这里已经被统一成 `gearbox`，拿不到竖型信息。
     * 表达式与 `CustomBlockListener.onAttemptPlace` 里的判定逐字一致（同一份
     * [GearType.GEARBOX_ITEM_IDS] 集合），两处必须同步，否则预览与实放会各算一个轴。
     */
    fun isVerticalGearboxItem(heldCeId: String?): Boolean =
        heldCeId != null &&
            heldCeId in GearType.GEARBOX_ITEM_IDS &&
            heldCeId != GearType.GEARBOX.id

    /** 点击家具时走哪条放置路径。 */
    enum class Route {
        /** 沿轴延伸（放置引导的箭头）。 */
        EXTEND,

        /** 放在点击面外侧一格。 */
        FACE,

        /** 不接管，交回 CE / 其它监听。 */
        IGNORE,
    }

    /**
     * 点击已登记家具时的路由（纯函数，保证一次点击只走一条路径）。
     *
     * - 手里不是 create 家具物品，或是曲柄（曲柄吸附另有处理器）→ [Route.IGNORE]；
     * - 手里与被点的传动件是同一个件、且该件轴向上有可延伸的空位（箭头存在）→ [Route.EXTEND]；
     * - 其余 → [Route.FACE]。
     *
     * @param heldCeId 主手物品的 CE id（不含命名空间）；非家具物品传 null
     * @param clickedCeId 被点格登记的 CE id（不含命名空间）
     * @param extendTargetExists 被点件沿轴是否有可延伸的空位
     */
    fun route(heldCeId: String?, heldIsFurniture: Boolean, clickedCeId: String?, extendTargetExists: Boolean): Route {
        if (heldCeId == null || !heldIsFurniture) return Route.IGNORE
        if (GearType.byId(heldCeId) == GearType.CRANK) return Route.IGNORE
        if (clickedCeId != null && heldCeId == clickedCeId && GearType.byId(heldCeId) != null && extendTargetExists) {
            return Route.EXTEND
        }
        return Route.FACE
    }

    /**
     * 延伸放置时等效的"点击面 + 玩家朝向"。
     *
     * 延伸没有真实点击面：取「从被点件指向目标格」的方向当点击面，
     * 玩家朝向取同一方向的水平分量（竖直延伸时保留玩家原朝向），
     * 这样 [orientation] 对贯通件得到的轴正是被点件的轴。
     */
    fun extendFace(fromX: Int, fromY: Int, fromZ: Int, toX: Int, toY: Int, toZ: Int): BlockFace =
        when (Triple(toX - fromX, toY - fromY, toZ - fromZ)) {
            Triple(0, 1, 0) -> BlockFace.UP
            Triple(0, -1, 0) -> BlockFace.DOWN
            Triple(1, 0, 0) -> BlockFace.EAST
            Triple(-1, 0, 0) -> BlockFace.WEST
            Triple(0, 0, 1) -> BlockFace.SOUTH
            else -> BlockFace.NORTH
        }

    /**
     * 由 CE 实际放出的家具（变体 + 原点 + yaw）反推锚点。
     *
     * @param cellX / cellY / cellZ 家具占据的格子（锚点坐标）
     * @param yOffset 原点相对格子底面的高度差（台阶 / 地毯 / 雪层上放置时非 0），交给锚点让模型贴合 CE 外壳
     * @param face 等效点击面（地面 UP、天花板 DOWN、贴墙 = 朝外方向）
     * @param playerFacing 等效玩家朝向（地面 / 天花板由 yaw 反推：yaw = 玩家 yaw + 180）
     */
    data class Placed(
        val cellX: Int, val cellY: Int, val cellZ: Int,
        val yOffset: Double,
        val face: BlockFace,
        val playerFacing: BlockFace,
    )

    /**
     * [pose] 的逆运算。所有判断只用 CE 写进家具实例的数据，所以手放、API 放、延伸放结果一致。
     *
     * - ground：格子 = `floor(x), round(y), floor(z)`（台阶顶面 y=.5 落到上一格，偏移 -0.5）；
     * - ceiling：原点在格子顶面，格子 = `round(y) - 1`；
     * - wall：原点在共用面上，格子 = 原点沿朝外方向推进半格后取整，高度取原点所在格。
     */
    fun placedFrom(variant: String, x: Double, y: Double, z: Double, yaw: Float): Placed {
        val snapped = snapYaw(yaw)
        return when (variant) {
            WALL -> {
                val face = when (snapped.toInt()) {
                    0 -> BlockFace.SOUTH
                    90 -> BlockFace.WEST
                    180 -> BlockFace.NORTH
                    else -> BlockFace.EAST
                }
                val cy = kotlin.math.floor(y).toInt()
                Placed(
                    kotlin.math.floor(x + face.modX * 0.5).toInt(), cy,
                    kotlin.math.floor(z + face.modZ * 0.5).toInt(),
                    // wall 的原点在格心高度（+0.5），偏移按"格底面 = 原点 - 0.5"算
                    y - 0.5 - cy, face, face,
                )
            }
            CEILING -> {
                val top = kotlin.math.floor(y + 0.5).toInt()
                Placed(
                    kotlin.math.floor(x).toInt(), top - 1, kotlin.math.floor(z).toInt(),
                    y - top, BlockFace.DOWN, facingOfYaw(snapped - 180f),
                )
            }
            else -> {
                val cy = kotlin.math.floor(y + 0.5).toInt()
                Placed(
                    kotlin.math.floor(x).toInt(), cy, kotlin.math.floor(z).toInt(),
                    y - cy, BlockFace.UP, facingOfYaw(snapped - 180f),
                )
            }
        }
    }

    /** 水平朝向 → Bukkit yaw（[facingOfYaw] 的逆；延伸时用它代替玩家真实 yaw）。 */
    fun yawOfFacing(facing: BlockFace): Float = wallYaw(facing)

    /** Bukkit yaw → 水平朝向（南 0、西 90、北 180、东 270）。 */
    fun facingOfYaw(yaw: Float): BlockFace = when (snapYaw(yaw).toInt()) {
        0 -> BlockFace.SOUTH
        90 -> BlockFace.WEST
        180 -> BlockFace.NORTH
        else -> BlockFace.EAST
    }

    /**
     * CE 家具元素的世界偏移：与 CE `Furniture.getRelativePosition` + `rotateHitboxOffset` 一致
     * （已验 26.10 字节码：yaw 0 → (-x, y, -z)，90 → (-z, y, x)，180 → (x, y, z)，270 → (z, y, -x)，
     * 再以 `(dx, dy, -dz)` 加到原点上）。只处理 90° 整数倍 yaw（rotation: four 的全部取值）。
     */
    fun elementOffset(yaw: Float, px: Double, py: Double, pz: Double): Triple<Double, Double, Double> {
        val (rx, rz) = when (snapYaw(yaw).toInt()) {
            0 -> -px to -pz
            90 -> -pz to px
            180 -> px to pz
            else -> pz to -px
        }
        return Triple(rx, py, -rz)
    }

    /**
     * CE 放置后展示元素的最终姿态：原点 + 按 yaw 旋转后的元素 position，translation / rotation 原样。
     * 预览实体直接用它，所以预览 = CE 实际外壳。
     */
    fun elementPose(pose: CePose, e: FurnitureVisuals.Element): com.linmumua.mucreate.preview.ElementPose {
        val (dx, dy, dz) = elementOffset(pose.yaw, e.px, e.py, e.pz)
        return com.linmumua.mucreate.preview.ElementPose(
            pose.x + dx, pose.y + dy, pose.z + dz, pose.yaw,
            e.tx, e.ty, e.tz, e.rx, e.ry, e.rz,
        )
    }

    /**
     * 方块上放置时 CE 地面家具的原点 Y：CE 用命中点的 Y（`getClickedLocation`），不是格子底面。
     * 1~7 层雪顶面由 SnowPlacementListener 改到雪格底面，这里同口径。
     */
    fun groundY(targetY: Int, hitY: Double, snappedToSnow: Boolean): Double =
        if (snappedToSnow) targetY.toDouble() else hitY

    /** 延伸时的玩家朝向：水平延伸取延伸方向，竖直延伸保留玩家原朝向。 */
    fun extendFacing(face: BlockFace, playerFacing: BlockFace): BlockFace =
        if (face == BlockFace.UP || face == BlockFace.DOWN) playerFacing else face
}
