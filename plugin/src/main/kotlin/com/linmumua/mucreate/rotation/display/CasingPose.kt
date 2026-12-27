package com.linmumua.mucreate.rotation.display

import com.linmumua.mucreate.placement.FurnitureVisuals
import org.bukkit.Location
import org.bukkit.World
import org.bukkit.util.Transformation
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3f
import java.io.File
import kotlin.math.roundToInt

/**
 * 静态外壳（casing）的展示姿态：**与原 CE 家具的 `item_display` 元素逐项一致**。
 *
 * 背景：传动件改成「CE 托管的透明方块 + 展示实体渲染」后，方块本身没有模型。
 * 转动部分由 模型 显示；**外壳**（`create:<id>_casing` 那层静态皮）由本包的
 * [CasingDisplay] 用 ItemDisplay 显示。CE 的单状态 `entity_renderer` 表达不了三轴朝向，
 * 所以姿态必须由插件自己算 —— 而算错就是「外壳和转动件错位/翻面」，因此这里严格复刻 CE。
 *
 * 原姿态的数据来源（两处，都是既有实现）：
 * 1. [FurnitureVisuals] 读 `plugins/CraftEngine/resources/create/configuration/furniture/` 下全部 yml
 *    里每个变体第一个 `item_display` 元素的 `position` / `translation` / `rotation`；
 * 2. [com.linmumua.mucreate.placement.FurniturePlacementPlan.pose] +
 *    [com.linmumua.mucreate.placement.FurniturePlacementPlan.elementPose]：变体 + 玩家 yaw →
 *    家具原点与 yaw → 元素的世界坐标。
 *
 * CE 元素三个字段的口径（已按 CE 26.10 行为核对）：
 * - `position`：元素在**家具局部坐标**里的偏移。家具按 yaw 转向后，这个偏移跟着转
 *   （CE 的 `Furniture.getRelativePosition`，注意它的 x 是镜像的，见 [elementOffset]）；
 * - `translation`：展示实体自身变换里的平移（Display 的 `Transformation.translation`）；
 * - `rotation`：展示实体自身变换里的左旋转，单位度、XYZ 顺序（`Quaternionf.rotationXYZ`）；
 * - `display_transform: none`：**不是**变换，是 `ItemDisplayTransform.NONE`（原生模型，不套
 *   firstperson/ground/fixed 那套显示变换），由 [CasingDisplay] 落实。
 *
 * 所以「与原姿态一致」= 实体放在 `position` 换算出的世界坐标、实体 yaw = 家具 yaw、
 * 再把 `translation` / `rotation` 原样交给实体变换。因为位置里已经含了元素偏移，
 * 变换里不需要再补位移，[matrix] 就是 `T × R × S`。
 *
 * 线程：本类是纯数据 + 纯函数，任意线程可构造/读；只有 [CasingDisplay] 才碰实体。
 *
 * @author linmumua
 */
data class CasingPose(
    /** CE 变体名：`ground` / `wall` / `ceiling`（见 [GROUND] / [WALL] / [CEILING]）。 */
    val variant: String,
    /** 部件 ceId（不含 `create:` 命名空间），仅用于日志与诊断。 */
    val ceId: String,
    /** 实体 yaw（度，吸附到 90° 的整数倍）。家具朝向由**实体 yaw** 承载，不是变换里的旋转。 */
    val yaw: Float,
    /** 实体世界坐标 X（已含元素 `position` 的世界偏移）。 */
    val x: Double,
    /** 实体世界坐标 Y。 */
    val y: Double,
    /** 实体世界坐标 Z。 */
    val z: Double,
    /** 变换平移 X。 */
    val tx: Float,
    /** 变换平移 Y。 */
    val ty: Float,
    /** 变换平移 Z。 */
    val tz: Float,
    /** 变换左旋转 X（度）。 */
    val rx: Float,
    /** 变换左旋转 Y（度）。 */
    val ry: Float,
    /** 变换左旋转 Z（度）。 */
    val rz: Float,
    /** 变换缩放（CE 元素未给 scale 时为 1）。 */
    val scale: Float = 1f,
) {

    /** 实体该放在哪（含 yaw）。 */
    fun location(world: World): Location = Location(world, x, y, z, yaw, 0f)

    /** 交给 `setTransformation(...)` 的等价对象（右旋转恒为单位）。 */
    fun transformation(): Transformation = Transformation(
        Vector3f(tx, ty, tz),
        rotationQuaternion(),
        Vector3f(scale, scale, scale),
        Quaternionf(),
    )

    /** 左旋转四元数，与原 CE 元素一致（XYZ 顺序、度 → 弧度）。 */
    fun rotationQuaternion(): Quaternionf = Quaternionf().rotationXYZ(
        Math.toRadians(rx.toDouble()).toFloat(),
        Math.toRadians(ry.toDouble()).toFloat(),
        Math.toRadians(rz.toDouble()).toFloat(),
    )

    /**
     * 变换矩阵（列主序，与 JOML `Matrix4f` 同布局）：`T × R × S`，
     * 对应 CE 的 `display_transform: none` 元素（右旋转为单位）。
     */
    fun matrix4f(): Matrix4f = Matrix4f().translationRotateScale(
        Vector3f(tx, ty, tz),
        rotationQuaternion(),
        Vector3f(scale, scale, scale),
    )

    /** [matrix4f] 的列主序数组形式（单测与不走 JOML 的调用方用）。 */
    fun matrix(): FloatArray = FloatArray(16).also { matrix4f().get(it) }

    override fun toString(): String =
        "CasingPose($ceId/$variant yaw=$yaw pos=($x,$y,$z) t=($tx,$ty,$tz) r=($rx,$ry,$rz) s=$scale)"

    companion object {

        /** CE 地面变体（原点在格底面中心）。 */
        const val GROUND: String = "ground"

        /** CE 贴墙变体（原点在格心高度、朝外那一侧的内表面中心）。 */
        const val WALL: String = "wall"

        /** CE 挂顶变体（原点在格顶面中心）。 */
        const val CEILING: String = "ceiling"

        /**
         * 由「方块坐标 + 变体 + 家具 yaw + 元素姿态」算出最终姿态（纯函数）。
         *
         * @param x / y / z 方块整数坐标（锚点所在格）
         * @param variant [GROUND] / [WALL] / [CEILING]；未知值按 [GROUND] 处理
         * @param yaw 家具朝向（度）。地面/挂顶件用玩家 yaw + 180 吸附后的值；贴墙件用朝外方向
         * @param ceId 部件 ceId（仅诊断用）
         * @param e 该变体第一个 `item_display` 元素（来自 [FurnitureVisuals]）
         * @param yOffset 竖直修正（格，纯表现；台阶/雪层上放置时非 0，与锚点同口径）
         */
        fun of(
            x: Int,
            y: Int,
            z: Int,
            variant: String,
            yaw: Float,
            ceId: String,
            e: FurnitureVisuals.Element,
            yOffset: Double = 0.0,
        ): CasingPose {
            val v = normalizeVariant(variant)
            val snapped = snapYaw(yaw)
            val (ox, oy, oz) = origin(x, y, z, v, snapped, yOffset)
            val (dx, dy, dz) = elementOffset(snapped, e.px, e.py, e.pz)
            return CasingPose(
                variant = v,
                ceId = ceId,
                yaw = snapped,
                x = ox + dx, y = oy + dy, z = oz + dz,
                tx = e.tx, ty = e.ty, tz = e.tz,
                rx = e.rx, ry = e.ry, rz = e.rz,
            )
        }

        /**
         * 从 CE 家具配置里取元素并算姿态（[of] 的便捷入口）。
         *
         * @param dataRoot **`plugins/` 目录**（插件数据目录的父级）。[FurnitureVisuals] 会在它下面
         *        自己拼 `CraftEngine/resources/create/configuration/furniture`，所以这里传服务器根目录
         *        会让读取路径少一层、一个家具配置都读不到（外壳静默不生成）。
         *        调用方用 `BlockPlacement.casingDataRoot(dataFolder)` 得到该值。
         * @return 该变体没有 `item_display` 元素且不在 [FurnitureVisuals.rotorElement] 的兜底表里时返回 null
         */
        fun resolve(
            dataRoot: File,
            ceId: String,
            variant: String,
            x: Int,
            y: Int,
            z: Int,
            yaw: Float,
            yOffset: Double = 0.0,
        ): CasingPose? {
            val e = FurnitureVisuals.element(dataRoot, ceId, normalizeVariant(variant)) ?: return null
            return of(x, y, z, variant, yaw, ceId, e, yOffset)
        }

        /** 变体名归一：大小写/未知值都落到 [GROUND]（CE 也是缺省即地面）。 */
        fun normalizeVariant(variant: String?): String = when (variant?.lowercase()) {
            WALL -> WALL
            CEILING -> CEILING
            else -> GROUND
        }

        /** 吸附到最近的 90°，结果落在 `[0, 360)`。 */
        fun snapYaw(yaw: Float): Float {
            val snapped = (yaw / 90f).roundToInt() * 90
            return (((snapped % 360) + 360) % 360).toFloat()
        }

        /**
         * 家具原点（世界坐标，**未加元素 position 偏移**）。
         *
         * 与 CE 家具锚点一致：
         * - `ground`：格底面中心 `(x+0.5, y, z+0.5)`；
         * - `ceiling`：格顶面中心 `(x+0.5, y+1, z+0.5)`；
         * - `wall`：格心高度、朝外方向的**背面**那一侧表面中心 —— 朝外是 +Z（yaw 0）时取
         *   `z`，朝外是 -Z（yaw 180）时取 `z+1`。看起来"反了一格"是正常的：CE 把
         *   家具原点钉在世界坐标上，元素自己再用 `position` 推回格心（例如
         *   `position: 0,0,0.5`），两者相消后外壳正好落在方块中心。
         */
        fun origin(
            x: Int,
            y: Int,
            z: Int,
            variant: String,
            yaw: Float,
            yOffset: Double = 0.0,
        ): Triple<Double, Double, Double> = when (normalizeVariant(variant)) {
            WALL -> {
                val (ox, oz) = outward(snapYaw(yaw))
                Triple(x + 0.5 - ox * 0.5, y + 0.5 + yOffset, z + 0.5 - oz * 0.5)
            }
            CEILING -> Triple(x + 0.5, y + 1.0 + yOffset, z + 0.5)
            else -> Triple(x + 0.5, y.toDouble() + yOffset, z + 0.5)
        }

        /**
         * 元素 `position` 的世界偏移：先取局部偏移的镜像 `(-px, py, pz)`，再绕 Y 转 yaw。
         *
         * 为什么 x 要先取反：CE 的 `Furniture.getRelativePosition` 对局部坐标做了 x 镜像
         * （已验 26.10 字节码：yaw 0 → `(-x, y, -z)`，再以 `(dx, dy, -dz)` 加回原点）。
         * 这里的实现是把那次换算整理成"镜像 + 平面内旋转"的等价形式：
         * yaw 0 → `(-px, pz)`、90 → `(-pz, -px)`、180 → `(px, -pz)`、270 → `(pz, px)`。
         * `FurniturePlacementPlan.elementOffset` 是同一件事的原始写法，单测逐项对照两边的结果。
         */
        fun elementOffset(yaw: Float, px: Double, py: Double, pz: Double): Triple<Double, Double, Double> {
            val (rx, rz) = rotateXZ(-px, pz, snapYaw(yaw))
            return Triple(rx, py, rz)
        }

        /** 贴墙件「朝外」的水平单位方向：南 +Z（yaw 0）、西 -X（90）、北 -Z（180）、东 +X（270）。 */
        fun outward(yaw: Float): Pair<Double, Double> = when (snapYaw(yaw).toInt()) {
            0 -> 0.0 to 1.0
            90 -> -1.0 to 0.0
            180 -> 0.0 to -1.0
            else -> 1.0 to 0.0
        }

        /** 在 XZ 平面内绕 Y 轴按 [yaw]（度，90° 整数倍）旋转一个二维向量。 */
        private fun rotateXZ(ux: Double, uz: Double, yaw: Float): Pair<Double, Double> =
            when (yaw.toInt()) {
                0 -> ux to uz
                90 -> -uz to ux
                180 -> -ux to -uz
                else -> uz to -ux
            }
    }
}
