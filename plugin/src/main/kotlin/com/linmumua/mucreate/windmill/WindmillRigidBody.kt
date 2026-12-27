package com.linmumua.mucreate.windmill

import com.linmumua.mucreate.gear.GearAxis
import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * 风车刚体旋转数学（纯函数，不依赖 Bukkit）。
 *
 * ## 要解决的渲染问题
 *
 * 风车是一圈**帆拼成的多格结构**，要整体绕轴承轴心旋转。展示实体只能一格一个，
 * 所以结构必须被切成 N 片，每片一个展示实体，再由这里算出每片的姿态。
 *
 * ## 为什么是"逻辑整体、渲染分片"
 *
 * 展示实体（`ItemDisplay`）的变换顺序是：
 *
 * ```
 * 世界点 = 实体位置 + translation + leftRotation · p
 * ```
 *
 * 注意 **`translation` 不被 `leftRotation` 旋转**（先平移后旋转，平移量是实体局部
 * 空间里的世界分量）。取
 *
 * ```
 * Eᵢ = C + Bᵢ            实体的固定位置（C = 轴心，Bᵢ = 第 i 片的局部基点）
 * leftRotation = R(θ)    全局共享
 * translation  = R(θ)·Bᵢ − Bᵢ
 * ```
 *
 * 代入：
 *
 * ```
 * 世界点 = (C + Bᵢ) + (R(θ)Bᵢ − Bᵢ) + R(θ)·p = C + R(θ)(Bᵢ + p)
 * ```
 *
 * 正是**刚体绕 C 旋转**。这是代数恒等，不是近似 —— 所以整套结构看起来是一块整体，
 * 而不是"每片各自转一下"。
 *
 * ## 为什么用四元数而不是欧拉角
 *
 * 多片共享同一个 θ，欧拉角在合成顺序上容易出歧义（先绕哪根轴），
 * 而四元数对任意轴是统一的；项目现有的展示层（`MotionDisplay` / `MotionLayerTicker`）
 * 也是 `Quaternionf` 口径，这里直接对接，不需要在调用处换算。
 *
 * ## 精度
 *
 * 内部一律 double 计算（罗德里格斯公式），只在**产出**时降到 `Quaternionf` / `Vector3f`，
 * 与展示层类型一致。这样单测可以按 double 口径钉住几何不变量，
 * 而浮点误差只出现在最后一步转换。
 *
 * @author linmumua
 */
object WindmillRigidBody {

    /** 纯坐标向量（double），与 Bukkit/JOML 解耦，便于单测。 */
    data class Vec3(val x: Double, val y: Double, val z: Double) {

        operator fun plus(o: Vec3): Vec3 = Vec3(x + o.x, y + o.y, z + o.z)

        operator fun minus(o: Vec3): Vec3 = Vec3(x - o.x, y - o.y, z - o.z)

        operator fun times(s: Double): Vec3 = Vec3(x * s, y * s, z * s)

        fun dot(o: Vec3): Double = x * o.x + y * o.y + z * o.z

        fun cross(o: Vec3): Vec3 = Vec3(
            y * o.z - z * o.y,
            z * o.x - x * o.z,
            x * o.y - y * o.x,
        )

        /** 模长。 */
        fun length(): Double = kotlin.math.sqrt(dot(this))

        /** 到另一点的距离。 */
        fun distanceTo(o: Vec3): Double = (this - o).length()
    }

    /** 单片帆要写进展示实体的姿态。 */
    data class Pose(
        /** 左乘旋转，**全套共用同一个**（`R(θ)`）。 */
        val leftRotation: Quaternionf,
        /** 平移量（格），每片不同：`R(θ)·Bᵢ − Bᵢ`。 */
        val translation: Vector3f,
    )

    /** [GearAxis] → 单位轴向量。 */
    fun axisVector(axis: GearAxis): Vec3 = when (axis) {
        GearAxis.X -> Vec3(1.0, 0.0, 0.0)
        GearAxis.Y -> Vec3(0.0, 1.0, 0.0)
        GearAxis.Z -> Vec3(0.0, 0.0, 1.0)
    }

    /** 角度归一化到 `[0, 360)`：θ 与 θ+360k 必须给出同一姿态，否则长跑会累积成大数丢精度。 */
    fun normalizeDegrees(degrees: Double): Double {
        val m = ((degrees % 360.0) + 360.0) % 360.0
        return if (m >= 360.0) 0.0 else m
    }

    /**
     * 罗德里格斯旋转：把 [v] 绕 [axis] 转 [degrees] 度（右手定则）。
     *
     * `R·v = cosθ·v + sinθ·(A×v) + (1−cosθ)(A·v)·A`
     */
    fun rotate(v: Vec3, axis: GearAxis, degrees: Double): Vec3 {
        val a = axisVector(axis)
        val rad = Math.toRadians(normalizeDegrees(degrees))
        val c = kotlin.math.cos(rad)
        val s = kotlin.math.sin(rad)
        return v * c + a.cross(v) * s + a * (a.dot(v) * (1.0 - c))
    }

    /** 把一个世界点绕 [pivot] 旋转 [degrees] 度。 */
    fun rotateAbout(point: Vec3, pivot: Vec3, axis: GearAxis, degrees: Double): Vec3 =
        pivot + rotate(point - pivot, axis, degrees)

    /**
     * 共享左乘旋转 `R(θ)`，与展示层 `Quaternionf` 口径一致。
     *
     * 只做一次转换：`Quaternionf.rotationAxis` 是 float，但 θ 已归一化，
     * 所以误差只来自单次三角函数，不会随运行时间漂移。
     */
    fun leftRotation(axis: GearAxis, degrees: Double): Quaternionf {
        val a = axisVector(axis)
        return Quaternionf().rotationAxis(
            Math.toRadians(normalizeDegrees(degrees)).toFloat(),
            a.x.toFloat(),
            a.y.toFloat(),
            a.z.toFloat(),
        )
    }

    /**
     * 单片的平移量 `R(θ)·B − B`。
     *
     * 用 double 算完再降 float：这是每帧主力计算，double 中间量让
     * 「θ 很小但 B 很远」时的相减不丢有效位。
     */
    fun translation(base: Vec3, axis: GearAxis, degrees: Double): Vector3f {
        val moved = rotate(base, axis, degrees)
        return Vector3f(
            (moved.x - base.x).toFloat(),
            (moved.y - base.y).toFloat(),
            (moved.z - base.z).toFloat(),
        )
    }

    /**
     * 整套帆的姿态：共享一个 `leftRotation`，每片一个 `translation`。
     *
     * @param bases 每片帆的局部基点（相对轴心的世界轴对齐偏移）
     */
    fun poses(bases: List<Vec3>, axis: GearAxis, degrees: Double): List<Pose> {
        val rot = leftRotation(axis, degrees)
        return bases.map { Pose(rot, translation(it, axis, degrees)) }
    }

    /**
     * 按展示实体的真实变换顺序复算世界点，供单测与诊断使用。
     *
     * 刻意**逐项照抄** `世界点 = 实体位置 + translation + leftRotation · p`：
     * 若哪天有人把某个分量放进右乘（`rightRotation`），这个函数和它的用例就会立刻炸，
     * 而不是等到线上看见结构"散架"。
     *
     * @param entityPos 实体位置 `Eᵢ`（= C + Bᵢ）
     * @param localPoint 展示实体局部的模型点 `p`
     */
    fun worldPointOf(entityPos: Vec3, pose: Pose, localPoint: Vec3): Vec3 {
        val rotated = Quaternionf(pose.leftRotation).transform(
            Vector3f(localPoint.x.toFloat(), localPoint.y.toFloat(), localPoint.z.toFloat()),
        )
        return Vec3(
            entityPos.x + pose.translation.x.toDouble() + rotated.x.toDouble(),
            entityPos.y + pose.translation.y.toDouble() + rotated.y.toDouble(),
            entityPos.z + pose.translation.z.toDouble() + rotated.z.toDouble(),
        )
    }
}
