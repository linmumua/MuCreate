package com.linmumua.mucreate.sail

import org.joml.Quaternionf
import org.joml.Vector3f

/**
 * 帆的**唯一姿态权威**：把 `create:block/<color>_sail` 这个真实模型摆到帆布面上。
 *
 * ## 为什么必须只有一份
 *
 * 静态展示（[SailDisplay]）、预览（A7）、风车装配（A3）都要把同一片帆画在同一个位置。
 * 一旦各自推导，就会出现"预览看着对、放下差半格"这类**只能在实机发现**的分歧 ——
 * 之前正是因为有两套（一套查旧家具元素表、一套解模型坐标）才需要本类来收口。
 *
 * 本类采用**解方程**的那一套，因为它不依赖任何可能被删掉的 CE 家具配置：
 *
 * 1. 帆布在模型里的位置取自 `create:block/<color>_sail` 的 `"Sail"` 元素
 *    （16 色与帆框共用同一份几何）：`from [0,9,0] to [16,10,16]`
 *    ⇒ 帆布中心在模型坐标 `(8, 9.5, 8)` px，即格内 `(0.5, 9.5/16, 0.5)`。
 * 2. 倾角来自 [SailGeometry.modelRotationX] / [SailGeometry.modelYawDegrees]
 *    （竖向两态与既有 CE 家具变体 `ground`/`ceiling` 一致；横向 yaw 与
 *    `FurniturePlacementPlan.wallYaw` 同口径）。
 * 3. 平移**不是查表**，而是解出来的：
 *    `translation = 目标帆布中心 − 格中心 − R·(模型帆布中心 − 格中心)`。
 *
 * 自检：竖向两态解出来的平移必须等于 [SailGeometry.modelTranslation] 独立推导的
 * `−7/16` / `+7/16`。两条不同路径结果一致，才说明"板在哪一侧"没搞反
 * （用例见 `SailPoseTest`）。
 *
 * ## 坐标系
 *
 * 展示实体的位置恒取**格中心** `(x+0.5, y+0.5, z+0.5)`（[entityLocation]），
 * 所有偏移都放进变换里。这样"实体位置"与"模型位置"不会再各错一半互相抵消。
 *
 * @author linmumua
 */
object SailPose {

    /**
     * 帆布元素在模型坐标里的中心（格为单位，原点在方块最小角）。
     *
     * 来自 `create:block/<color>_sail` 的 `"Sail"` 元素 `from [0,9,0] to [16,10,16]`。
     * 换模型几何只需要改这三个常量，不需要重推一张六态平移表。
     */
    const val MODEL_CANVAS_X: Double = 8.0 / 16.0
    const val MODEL_CANVAS_Y: Double = 9.5 / 16.0
    const val MODEL_CANVAS_Z: Double = 8.0 / 16.0

    /** 方块几何中心：展示实体原点对应的位置。 */
    const val BLOCK_CENTER: Double = 0.5

    /**
     * 一次姿态。
     *
     * @param translation 写进 `Transformation.translation` 的值（格为单位）
     * @param rotation    写进 `Transformation.leftRotation` 的值
     */
    data class Pose(val translation: Vector3f, val rotation: Quaternionf)

    /** 该法线的姿态（旋转 + 平移）。 */
    fun of(normal: SailNormal): Pose {
        val rotation = rotation(normal)
        return Pose(translation(normal, rotation), rotation)
    }

    /**
     * 姿态旋转 = `Ry(−yaw) · Rx(倾角)`：先把帆布从"水平朝上"转到目标倾角，
     * 再绕世界 Y 轴转到目标水平方向。
     *
     * `yaw` 取负：项目 yaw 是"俯视顺时针"（南 0 → 西 90），JOML 的 `rotationY`
     * 是右手系逆时针，两者差一个符号。
     */
    fun rotation(normal: SailNormal): Quaternionf {
        val rx = Math.toRadians(SailGeometry.modelRotationX(normal).toDouble()).toFloat()
        val yaw = Math.toRadians(SailGeometry.modelYawDegrees(normal).toDouble()).toFloat()
        return Quaternionf().rotationY(-yaw).mul(Quaternionf().rotationX(rx))
    }

    /** 模型帆布中心相对实体原点（格中心）的偏移。 */
    fun modelOffset(): Vector3f = Vector3f(
        (MODEL_CANVAS_X - BLOCK_CENTER).toFloat(),
        (MODEL_CANVAS_Y - BLOCK_CENTER).toFloat(),
        (MODEL_CANVAS_Z - BLOCK_CENTER).toFloat(),
    )

    /**
     * 姿态平移：让帆布中心落在 [SailGeometry.canvasBox] 的中心上。
     *
     * @param rotation 不传则按 [rotation] 现算；传入可避免重复构造四元数
     */
    fun translation(normal: SailNormal, rotation: Quaternionf = rotation(normal)): Vector3f {
        val offset = modelOffset()
        // 转好之后帆布中心落在实体原点的哪里
        rotation.transform(offset)
        val target = SailGeometry.canvasBox(normal)
        return Vector3f(
            (target.centerX - BLOCK_CENTER).toFloat() - offset.x,
            (target.centerY - BLOCK_CENTER).toFloat() - offset.y,
            (target.centerZ - BLOCK_CENTER).toFloat() - offset.z,
        )
    }

    /**
     * 该姿态下帆布中心**实际**落到的位置（格内局部坐标）。
     *
     * 只给测试与诊断：把"实体原点 + 平移 + 旋转后的模型偏移"重新加一遍，
     * 用来断言结果确实在 [SailGeometry.canvasBox] 里 —— "模型在中心、碰撞差半格"不会再来。
     */
    fun canvasCenterOf(normal: SailNormal): Triple<Double, Double, Double> {
        val pose = of(normal)
        val offset = modelOffset()
        pose.rotation.transform(offset)
        return Triple(
            BLOCK_CENTER + pose.translation.x + offset.x.toDouble(),
            BLOCK_CENTER + pose.translation.y + offset.y.toDouble(),
            BLOCK_CENTER + pose.translation.z + offset.z.toDouble(),
        )
    }

    /** 展示实体应放的世界位置（格中心）；姿态偏移全部在变换里。 */
    fun entityLocation(
        world: org.bukkit.World,
        x: Int,
        y: Int,
        z: Int,
    ): org.bukkit.Location = org.bukkit.Location(world, x + BLOCK_CENTER, y + BLOCK_CENTER, z + BLOCK_CENTER)

    /** 诊断用：该法线的角度口径。 */
    fun describe(normal: SailNormal): String =
        "normal=${normal.ceValue} rx=${SailGeometry.modelRotationX(normal)}° " +
            "yaw=${SailGeometry.modelYawDegrees(normal)}°"
}
